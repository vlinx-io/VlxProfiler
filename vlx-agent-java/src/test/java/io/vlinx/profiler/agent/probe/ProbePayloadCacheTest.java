package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ProbePayloadCache}: normalization, two-tier hits, and single-intern-per-template
 * behavior across dynamic string concatenations.
 */
class ProbePayloadCacheTest {

    /** In-memory counting sink replacing JNI calls during unit tests. */
    private static final class CountingInterner implements ProbePayloadCache.Interner {
        final Map<String, Integer> ids = new LinkedHashMap<>();
        final List<String> internCalls = new ArrayList<>();
        final Map<Integer, String> samples = new HashMap<>();

        @Override
        public int intern(String template) {
            internCalls.add(template);
            // Mirrors native string-pool deduplication: identical templates receive the same ID.
            return ids.computeIfAbsent(template, k -> ids.size() + 1);
        }

        @Override
        public void noteSample(int templateId, String rawExample) {
            samples.putIfAbsent(templateId, rawExample);
        }
    }

    private CountingInterner interner;

    @BeforeEach
    void setUp() {
        interner = new CountingInterner();
        ProbePayloadCache.reset();
        ProbePayloadCache.setInterner(interner);
    }

    @AfterEach
    void tearDown() {
        ProbePayloadCache.setInterner(null);
        ProbePayloadCache.reset();
    }

    @Test
    void concatenatedSqlQueriesCollapseToSingleInternCall() {
        int first = 0;
        for (int i = 0; i < 1000; i++) {
            // Fresh String instance on every iteration; L1 identity cache always misses.
            int id = ProbePayloadCache.idOf("select name from users where id = " + i,
                    ProbePayloadCache.KIND_SQL);
            if (i == 0) {
                first = id;
            }
            assertEquals(first, id, "All 1000 executions of the same SQL shape must share one ID");
        }
        assertEquals(1, interner.internCalls.size(),
                "Expected 1 native intern call across 1000 queries, got "
                        + interner.internCalls.size());
        assertEquals("select name from users where id = ?", interner.internCalls.get(0));
    }

    @Test
    void rawModeInternsEveryDistinctString() {
        // Baseline comparison showing why normalization is necessary for dynamic strings.
        for (int i = 0; i < 100; i++) {
            ProbePayloadCache.idOf("select name from users where id = " + i,
                    ProbePayloadCache.KIND_RAW);
        }
        assertEquals(100, interner.internCalls.size(),
                "Without normalization, 100 distinct strings require 100 intern calls");
    }

    @Test
    void constantSqlHitsThreadLocalReferenceCache() {
        String sql = "select a from t where b = 1";
        int id = ProbePayloadCache.idOf(sql, ProbePayloadCache.KIND_SQL);
        for (int i = 0; i < 100; i++) {
            assertEquals(id, ProbePayloadCache.idOf(sql, ProbePayloadCache.KIND_SQL));
        }
        assertEquals(1, interner.internCalls.size());
    }

    @Test
    void distinctTemplatesReceiveDistinctIds() {
        int a = ProbePayloadCache.idOf("select a from t where id = 1", ProbePayloadCache.KIND_SQL);
        int b = ProbePayloadCache.idOf("select b from t where id = 1", ProbePayloadCache.KIND_SQL);
        int c = ProbePayloadCache.idOf("insert into t values(1, 2)", ProbePayloadCache.KIND_SQL);
        assertNotEquals(a, b);
        assertNotEquals(a, c);
        assertNotEquals(b, c);
        assertEquals(3, interner.internCalls.size());
    }

    @Test
    void recordsSingleRawSamplePerTemplate() {
        int id = ProbePayloadCache.idOf("select name from users where id = 42",
                ProbePayloadCache.KIND_SQL);
        for (int i = 0; i < 50; i++) {
            ProbePayloadCache.idOf("select name from users where id = " + i,
                    ProbePayloadCache.KIND_SQL);
        }
        assertEquals(1, interner.samples.size(), "Expected one sample per template, not per call");
        assertEquals("select name from users where id = 42", interner.samples.get(id),
                "Sample must preserve the original concrete SQL statement");
    }

    @Test
    void levelOneReferenceCacheIsThreadLocalWhileTemplateIdsAreShared() throws Exception {
        // L1 is thread-private so another thread misses L1 and hits the shared L2 template table,
        // obtaining the exact same global template ID without another intern call.
        String sql = "select a from t where id = 1";
        int mine = ProbePayloadCache.idOf(sql, ProbePayloadCache.KIND_SQL);
        int[] theirs = new int[1];
        Thread other = new Thread(() ->
                theirs[0] = ProbePayloadCache.idOf(sql, ProbePayloadCache.KIND_SQL));
        other.start();
        other.join();
        assertEquals(mine, theirs[0], "Global template ID must match across threads");
        assertEquals(1, interner.internCalls.size(), "Shared L2 cache should intern template once");
    }

    @Test
    void returnsZeroForNullPayload() {
        assertEquals(0, ProbePayloadCache.idOf(null, ProbePayloadCache.KIND_SQL));
        assertEquals(0, ProbePayloadCache.idOf(null, ProbePayloadCache.KIND_RAW));
        assertTrue(interner.internCalls.isEmpty());
    }

    @Test
    void demoSqlShapesCollapseToExpectedTemplateCount() {
        for (int i = 0; i < 500; i++) {
            ProbePayloadCache.idOf("insert into users values(" + i + ", 'name" + i + "', 'city"
                    + (i % 7) + "')", ProbePayloadCache.KIND_SQL);
            ProbePayloadCache.idOf("insert into orders values(" + i + ", " + (i % 500) + ", "
                    + (i * 13 % 997) + ")", ProbePayloadCache.KIND_SQL);
            ProbePayloadCache.idOf("select name from users where id = 42",
                    ProbePayloadCache.KIND_SQL);
            ProbePayloadCache.idOf("update orders set amount = amount + 1 where id = "
                    + (i % 500), ProbePayloadCache.KIND_SQL);
        }
        assertEquals(4, interner.ids.size(),
                "Expected 4 distinct SQL templates: " + interner.ids.keySet());
    }
}
