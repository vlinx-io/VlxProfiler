package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link RedisKeyNormalizer}.
 *
 * <p>Follows the same conservative rule as URL normalization: <b>prefer under-merging over false
 * merging</b>. Replacing {@code added} in {@code cache:added} as a hex string would merge distinct
 * key namespaces into one bucket and mislead diagnosis, whereas leaving an unrecognized segment
 * intact merely produces extra templates.
 */
class RedisKeyNormalizerTest {

    private static String norm(String command) {
        char[] buf = new char[RedisKeyNormalizer.MAX_LENGTH];
        int len = RedisKeyNormalizer.normalize(command, buf);
        return new String(buf, 0, len);
    }

    @Test
    void numericKeySegmentsReplacedWithPlaceholder() {
        assertEquals("GET user:{}", norm("GET user:12345"));
        assertEquals(norm("GET user:1"), norm("GET user:999999"));
        assertEquals("HGET order:{}:items", norm("HGET order:88:items"));
    }

    @Test
    void uuidAndLongHexSegmentsReplacedWithPlaceholder() {
        assertEquals("GET session:{}",
                norm("GET session:3f2504e0-4f89-11d3-9a0c-0305e82c3301"));
        assertEquals("GET token:{}", norm("GET token:a3f5c9d2e8b14760aa93"));
    }

    @Test
    void commandNamePreservedAndSeparatesReadsFromWrites() {
        // Reads and writes on the same key must remain distinct templates so read vs. write
        // latency is not conflated.
        assertNotEquals(norm("GET user:1"), norm("SETEX user:1"));
        assertEquals("SETEX user:{}", norm("SETEX user:1"));
    }

    @Test
    void mixedAlphanumericAndShortHexSegmentsPreserved() {
        // Segments such as v2 and shard3 typically denote real namespaces
        assertEquals("GET v2:user:{}", norm("GET v2:user:7"));
        assertEquals("GET shard3:cache:{}", norm("GET shard3:cache:99"));
        // Short hex strings overlap with English words and must be left untouched
        assertEquals("GET cache:added", norm("GET cache:added"));
        assertEquals("GET cafe:beef", norm("GET cafe:beef"));
    }

    @Test
    void multiKeyCommandsPreserveExtraKeyCount() {
        assertEquals("MGET user:{} +2", norm("MGET user:1 +2"));
        // Different keys with the same batch arity collapse into one template
        assertEquals(norm("MGET user:1 +2"), norm("MGET user:77 +2"));
        // Different batch arities stay separate so batch size remains visible
        assertNotEquals(norm("MGET user:1 +2"), norm("MGET user:1 +30"));
    }

    @Test
    void keylessCommandsRetainOnlyCommandName() {
        assertEquals("PING", norm("PING"));
        assertEquals("FLUSHDB", norm("FLUSHDB"));
    }

    @Test
    void tenThousandDistinctKeysCollapseIntoHandfulOfTemplates() {
        Set<String> templates = new HashSet<>();
        for (int i = 0; i < 10000; i++) {
            templates.add(norm("GET user:" + i));
            templates.add(norm("SETEX session:" + i));
            templates.add(norm("HGET order:" + i + ":items"));
        }
        assertEquals(3, templates.size(), "Three key patterns should produce three templates: " + templates);
    }

    @Test
    void overlongKeysTruncateWithinBufferLimit() {
        StringBuilder key = new StringBuilder("GET ");
        for (int i = 0; i < 500; i++) {
            key.append("seg").append(i).append(':');
        }
        char[] buf = new char[RedisKeyNormalizer.MAX_LENGTH];
        int len = RedisKeyNormalizer.normalize(key.toString(), buf);
        assertTrue(len > 0 && len <= RedisKeyNormalizer.MAX_LENGTH,
                "Truncated length must fit within buffer limit, actual: " + len);
    }

    @Test
    void nullAndEmptyInputsHandledSafely() {
        assertEquals(0, RedisKeyNormalizer.normalize(null, new char[16]));
        assertEquals("", norm(""));
    }
}
