package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.ProbeEventCursor;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ProbeHotSpots} payload grouping, index-vs-text equivalence, sorting, and filtering.
 */
class ProbeHotSpotsTest {

    private static final long MS = 1_000_000L;

    /**
     * Three SQL templates across two endpoints, pairing heavy low-count calls (2 * 40 ms + 5 ms)
     * against light high-count calls (12 * 1 ms and 10 * 2 ms) so sort orders diverge.
     */
    private static ProbeEventCursor sample() {
        ProbeFixture f = new ProbeFixture();
        for (int i = 0; i < 2; i++) {
            f.add((10 + i) * MS, 0, 40 * MS, "select count(*) from orders", "GET /reports/top");
            f.add((11 + i) * MS, 0, 1 * MS, "select name from users where id = ?",
                    "GET /reports/top");
        }
        for (int i = 0; i < 10; i++) {
            f.add((20 + i) * MS, 0, 2 * MS, "select amount from orders where id = ?",
                    "GET /orders/{}");
            f.add((21 + i) * MS, 0, 1 * MS, "select name from users where id = ?",
                    "GET /orders/{}");
        }
        // Failed execution to verify threwCount accounting
        f.add(30 * MS, 0, 5 * MS, "select count(*) from orders", "", true);
        return f.build();
    }

    @Test
    void aggregatesMultipleExecutionsOfSamePayloadIntoOneGroup() {
        ProbeHotSpots.Result result = ProbeHotSpots.byPayloadIndex(sample(), -1, "",
                ProbeHotSpots.Sort.TOTAL);
        assertEquals(3, result.groups().size(), "3 distinct templates across 25 events");

        ProbeHotSpots.Group top = result.groups().get(0);
        assertEquals("select count(*) from orders", top.payload());
        assertEquals(3, top.count(), "2 * 40 ms + 1 * 5 ms");
        assertEquals(85 * MS, top.totalNanos());
        assertEquals(40 * MS, top.maxNanos());
        assertEquals(5 * MS, top.minNanos());
        assertEquals(1, top.threwCount());
        assertEquals(85 * MS / 3, top.avgNanos());

        assertEquals(85 * MS + 20 * MS + 12 * MS, result.totalNanos());
    }

    @Test
    void groupingByIndexAndByTextProduceIdenticalResults() {
        ProbeEventCursor events = sample();
        for (ProbeHotSpots.Sort sort : ProbeHotSpots.Sort.values()) {
            List<ProbeHotSpots.Group> byIndex =
                    sortedByPayload(ProbeHotSpots.byPayloadIndex(events, -1, "", sort).groups());
            List<ProbeHotSpots.Group> byText =
                    sortedByPayload(ProbeHotSpots.byPayloadText(events, -1, "", sort).groups());
            assertEquals(byIndex, byText, "Index and text grouping must match for sort " + sort);
        }
    }

    @Test
    void groupingByTextMergesDuplicateStringPoolEntries() {
        ProbeFixture f = new ProbeFixture();
        f.add(1 * MS, 0, 3 * MS, "select 1", "");
        int duplicate = f.addDuplicateString("select 1");
        f.addRaw(2 * MS, 0, 7 * MS, duplicate, "");
        ProbeEventCursor events = f.build();

        assertEquals(2, ProbeHotSpots.byPayloadIndex(events, -1, "", ProbeHotSpots.Sort.TOTAL)
                .groups().size(), "Index grouping keeps distinct string-pool indices separate");

        List<ProbeHotSpots.Group> byText =
                ProbeHotSpots.byPayloadText(events, -1, "", ProbeHotSpots.Sort.TOTAL).groups();
        assertEquals(1, byText.size(), "Text grouping merges identical payload strings");
        assertEquals(2, byText.get(0).count());
        assertEquals(10 * MS, byText.get(0).totalNanos());
    }

    @Test
    void sortModesRankGroupsByRespectiveMetric() {
        ProbeEventCursor events = sample();
        assertEquals("select count(*) from orders",
                first(events, ProbeHotSpots.Sort.TOTAL));
        assertEquals("select name from users where id = ?",
                first(events, ProbeHotSpots.Sort.COUNT));
        assertEquals("select count(*) from orders",
                first(events, ProbeHotSpots.Sort.MAX));
        assertEquals("select count(*) from orders",
                first(events, ProbeHotSpots.Sort.AVG));

        List<ProbeHotSpots.Group> byCount =
                ProbeHotSpots.byPayloadIndex(events, -1, "", ProbeHotSpots.Sort.COUNT).groups();
        assertEquals(12, byCount.get(0).count());
    }

    @Test
    void unfilteredCountEqualsSumAcrossSplits() {
        ProbeEventCursor events = sample();
        String shared = "select name from users where id = ?";
        long report = countOf(events, "GET /reports/top", shared);
        long orders = countOf(events, "GET /orders/{}", shared);
        long all = countOf(events, "", shared);

        assertEquals(2, report);
        assertEquals(10, orders);
        assertEquals(12, all);
    }

    @Test
    void splitFilterRequiresExactMatch() {
        ProbeEventCursor events = sample();
        assertEquals(0, ProbeHotSpots.byPayloadIndex(events, -1, "GET /reports",
                ProbeHotSpots.Sort.TOTAL).groups().size());
        assertEquals(2, ProbeHotSpots.byPayloadIndex(events, -1, "GET /reports/top",
                ProbeHotSpots.Sort.TOTAL).groups().size());
    }

    @Test
    void probeFilterRetainsOnlyMatchingProbeId() {
        ProbeFixture f = new ProbeFixture();
        f.add(1 * MS, 0, 3 * MS, "select 1", "");
        f.add(2 * MS, 1, 5 * MS, "GET /a", "");
        ProbeEventCursor events = f.build();

        List<ProbeHotSpots.Group> jdbc =
                ProbeHotSpots.byPayloadIndex(events, 0, "", ProbeHotSpots.Sort.TOTAL).groups();
        assertEquals(1, jdbc.size());
        assertEquals("select 1", jdbc.get(0).payload());
        assertEquals(0, jdbc.get(0).probeId());
    }

    @Test
    void retainsSlowestEventAsRepresentativeSample() {
        ProbeFixture f = new ProbeFixture();
        f.add(1 * MS, 0, 3 * MS, "select 1", "");
        f.add(2 * MS, 0, 9 * MS, "select 1", "");
        f.add(3 * MS, 0, 4 * MS, "select 1", "");
        ProbeEventCursor events = f.build();

        ProbeHotSpots.Group g = ProbeHotSpots.byPayloadIndex(events, -1, "",
                ProbeHotSpots.Sort.TOTAL).groups().get(0);
        assertEquals(1, g.sampleEventId(), "Event 1 is the slowest sample");
        assertEquals(9 * MS, g.maxNanos());
        assertEquals(3 * MS, g.minNanos());
    }

    @Test
    void emptyCursorReturnsEmptyResult() {
        ProbeHotSpots.Result result = ProbeHotSpots.byPayloadText(new ProbeFixture().build(),
                -1, "", ProbeHotSpots.Sort.TOTAL);
        assertTrue(result.groups().isEmpty());
        assertEquals(0, result.totalNanos());
    }

    @Test
    void unknownSortStringFallsBackToTotal() {
        assertEquals(ProbeHotSpots.Sort.TOTAL, ProbeHotSpots.Sort.parse("unknown"));
        assertEquals(ProbeHotSpots.Sort.TOTAL, ProbeHotSpots.Sort.parse(null));
        assertEquals(ProbeHotSpots.Sort.COUNT, ProbeHotSpots.Sort.parse("count"));
        assertEquals(ProbeHotSpots.Sort.AVG, ProbeHotSpots.Sort.parse("avg"));
        assertEquals(ProbeHotSpots.Sort.MAX, ProbeHotSpots.Sort.parse("max"));
    }

    private static String first(ProbeEventCursor events, ProbeHotSpots.Sort sort) {
        return ProbeHotSpots.byPayloadIndex(events, -1, "", sort).groups().get(0).payload();
    }

    private static long countOf(ProbeEventCursor events, String split, String payload) {
        for (ProbeHotSpots.Group g : ProbeHotSpots.byPayloadIndex(events, -1, split,
                ProbeHotSpots.Sort.TOTAL).groups()) {
            if (g.payload().equals(payload)) {
                return g.count();
            }
        }
        return 0;
    }

    private static List<ProbeHotSpots.Group> sortedByPayload(List<ProbeHotSpots.Group> groups) {
        List<ProbeHotSpots.Group> out = new ArrayList<>(groups);
        out.sort(Comparator.comparing(ProbeHotSpots.Group::payload));
        return out;
    }
}
