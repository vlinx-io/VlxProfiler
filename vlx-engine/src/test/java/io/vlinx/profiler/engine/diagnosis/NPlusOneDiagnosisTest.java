package io.vlinx.profiler.engine.diagnosis;

import io.vlinx.profiler.snapshot.ProbeEventCursor;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Boundary tests for {@link NPlusOneDiagnosis}.
 *
 * <p>The defining property verified by {@link #highTotalCountAcrossRequestsNeverTriggersWithoutPerRequestRepeats}
 * is that N+1 depends strictly on repetition <i>within a single request</i>, never on total SQL
 * count across all requests.
 */
class NPlusOneDiagnosisTest {

    private static final long MILLI = 1_000_000L;
    private static final long DURATION = 60_000 * MILLI;

    /** Probe 0 is the HTTP split probe; probe 1 is the JDBC query probe. */
    private static final int HTTP_PROBE = 0;
    private static final int JDBC_PROBE = 1;
    private static final boolean[] SPLIT_PROBES = {true, false};

    private final DiagnosisFixture fixture = new DiagnosisFixture();
    private final NPlusOneDiagnosis diagnosis = new NPlusOneDiagnosis();

    /** Builder for synthetic request + nested JDBC probe event sequences. */
    private static final class Requests {
        final List<DiagnosisFixture.Probe> events = new ArrayList<>();
        long clock = 1000 * MILLI;

        /**
         * Appends one HTTP request enclosing {@code sql} child events sequentially on {@code threadId}.
         */
        Requests request(String endpoint, int threadId, List<String> sql, long each) {
            long start = clock;
            long span = Math.max(1, sql.size()) * each + each;
            events.add(new DiagnosisFixture.Probe(start, span, HTTP_PROBE, threadId,
                    endpoint, endpoint));
            long at = start + 1;
            for (String one : sql) {
                events.add(new DiagnosisFixture.Probe(at, each, JDBC_PROBE, threadId,
                        one, endpoint));
                at += each;
            }
            clock = start + span + each;
            return this;
        }

        /** Appends an unattributed SQL query outside any HTTP request (e.g. schema init or cron job). */
        Requests loose(String sql, int threadId, long each) {
            events.add(new DiagnosisFixture.Probe(clock, each, JDBC_PROBE, threadId, sql, ""));
            clock += each * 2;
            return this;
        }
    }

    private static List<String> repeat(String sql, int times) {
        List<String> out = new ArrayList<>(times);
        for (int i = 0; i < times; i++) {
            out.add(sql);
        }
        return out;
    }

    private DiagnosisContext context(Requests requests, DiagnosisOptions options) {
        ProbeEventCursor probes = fixture.probes(requests.events);
        return fixture.probeContext(probes, SPLIT_PROBES, DURATION, options);
    }

    @Test
    void repeatsWithinSingleRequestReportAtThresholdAndNotOneBelow() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        int threshold = options.nPlusOneMinRepeats();

        Requests over = new Requests().request("GET /report", 1,
                repeat("select name from users where id = ?", threshold), MILLI);
        assertEquals(1, diagnosis.run(context(over, options)).size(),
                "20 executions in a single request meets the threshold and must report");

        Requests under = new Requests().request("GET /report", 1,
                repeat("select name from users where id = ?", threshold - 1), MILLI);
        assertTrue(diagnosis.run(context(under, options)).isEmpty(),
                "19 executions is 1 short of the threshold and must not report");
    }

    @Test
    void highTotalCountAcrossRequestsNeverTriggersWithoutPerRequestRepeats() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        Requests requests = new Requests();
        // Benign point lookup: 1 query per request across 300 requests (300 total executions)
        for (int i = 0; i < 300; i++) {
            requests.request("GET /orders/{}", 1,
                    List.of("select amount from orders where id = ?"), MILLI);
        }
        // True N+1: 50 repeats per request across 4 requests (200 total executions, fewer than benign query)
        for (int i = 0; i < 4; i++) {
            requests.request("GET /report", 1,
                    repeat("select name from users where id = ?", 50), MILLI);
        }

        List<Conclusion> out = diagnosis.run(context(requests, options));
        assertEquals(1, out.size(), "Only the per-request repeated query should be reported");
        assertTrue(out.get(0).title().contains("select name from users"),
                "Reported wrong SQL template: " + out.get(0).title());
        assertTrue(out.get(0).title().contains("executed 50 times"), out.get(0).title());
    }

    @Test
    void unattributedEventsOutsideRequestsDoNotTriggerNPlusOne() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        Requests requests = new Requests();
        for (int i = 0; i < 100; i++) {
            requests.loose("insert into users values(?, ?)", 1, MILLI);
        }
        assertTrue(diagnosis.run(context(requests, options)).isEmpty(),
                "Batch statements outside request boundaries are not N+1");
    }

    @Test
    void queriesOnOtherThreadsAreNotAttributedUnderSplitProbes() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        Requests requests = new Requests();
        requests.request("GET /report", 1, List.of("select 1"), MILLI);
        // Thread 2 runs 50 concurrent queries; split-probe attribution is strictly same-thread
        long at = 1000 * MILLI + 1;
        for (int i = 0; i < 50; i++) {
            requests.events.add(new DiagnosisFixture.Probe(at, MILLI, JDBC_PROBE, 2,
                    "select name from users where id = ?", ""));
            at += MILLI;
        }
        assertTrue(diagnosis.run(context(requests, options)).isEmpty(),
                "Split-probe grouping must not attribute queries from a different thread");
    }

    @Test
    void requestContainerEventsNeverCountAsChildrenOfThemselves() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        Requests requests = new Requests();
        for (int i = 0; i < 50; i++) {
            requests.request("GET /orders/{}", 1, List.of(), MILLI);
        }
        assertTrue(diagnosis.run(context(requests, options)).isEmpty(),
                "50 invocations of an HTTP endpoint itself is not N+1");
    }

    @Test
    void singleOffendingRequestCapsConfidenceAtMediumUntilRepeatedAcrossRequests() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        Requests one = new Requests().request("GET /report", 1,
                repeat("select name from users where id = ?", 50), MILLI);
        Conclusion c = diagnosis.run(context(one, options)).get(0);
        assertEquals(Confidence.MEDIUM, c.confidence(),
                "A single offending request should be capped at MEDIUM confidence");

        Requests three = new Requests();
        for (int i = 0; i < 3; i++) {
            three.request("GET /report", 1,
                    repeat("select name from users where id = ?", 50), MILLI);
        }
        assertEquals(Confidence.HIGH, diagnosis.run(context(three, options)).get(0).confidence(),
                "Repetition across 3+ requests raises confidence to HIGH");
    }

    @Test
    void majorityUnattributedEventsLowerConfidenceToLow() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        Requests requests = new Requests();
        for (int i = 0; i < 3; i++) {
            requests.request("GET /report", 1,
                    repeat("select name from users where id = ?", 50), MILLI);
        }
        for (int i = 0; i < 400; i++) {
            requests.loose("insert into audit values(?)", 1, MILLI);
        }
        Conclusion c = diagnosis.run(context(requests, options)).get(0);
        assertEquals(Confidence.LOW, c.confidence(),
                "Confidence must drop to LOW when over half of probe events are unattributed");
        assertTrue(c.confidenceReason().contains("could not be attributed"), c.confidenceReason());
    }

    @Test
    void outOfRangeProbeIdsInMetadataAreCappedSafely() {
        boolean[] splits = DiagnosisContext.splitProbesOf(java.util.Map.of(
                "probe.0.split", "true",
                "probe.2147483647.name", "corrupted",
                "probe.2000000000.split", "true"));
        assertTrue(splits.length <= 4096, "Split-probe array must be capped; got " + splits.length);
        assertTrue(splits[0], "Valid probe ID 0 must still be recognized");
    }

    @Test
    void missingRequestBoundariesExplainRequiredAgentOptions() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        Requests requests = new Requests();
        for (int i = 0; i < 50; i++) {
            requests.loose("select name from users where id = ?", 1, MILLI);
        }
        DiagnosisContext context = fixture.probeContext(fixture.probes(requests.events),
                new boolean[]{false, false}, DURATION, options);
        String reason = diagnosis.unavailableReason(context);
        assertFalse(reason.isEmpty(), "Missing request boundaries must mark diagnosis unavailable");
        assertTrue(reason.contains("probes=jdbc:http") || reason.contains("trace=true"),
                "Reason must specify recording options: " + reason);
    }

    @Test
    void zeroProbeEventsRecommendColonSeparatedProbeList() {
        // Regression guard: top-level agent options split on commas while probe names split on colons.
        DiagnosisContext context = fixture.probeContext(
                fixture.probes(new java.util.ArrayList<>()), SPLIT_PROBES,
                DURATION, DiagnosisOptions.defaults());
        String reason = diagnosis.unavailableReason(context);
        assertFalse(reason.contains("probes=jdbc,http"),
                "Probe names must be separated by colons, never commas: " + reason);
        assertTrue(reason.contains("probes=jdbc:http"), reason);
    }

    @Test
    void tiedRequestRepeatCountsDeterministicallyPickEarliestRequest() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        Requests requests = new Requests();
        for (int i = 0; i < 6; i++) {
            requests.request("GET /report/" + i, 1,
                    repeat("select name from users where id = ?", 50), MILLI);
        }
        Conclusion first = diagnosis.run(context(requests, options)).get(0);
        assertEquals("GET /report/0", evidenceOf(first, "Endpoint"),
                "Ties must deterministically select the earliest request");

        Conclusion again = diagnosis.run(context(requests, options)).get(0);
        assertEquals(first.title(), again.title());
        assertEquals(first.verify(), again.verify());
    }

    @Test
    void conclusionCarriesVerifiableEvidenceAndMeasuredPhrasing() {
        DiagnosisOptions options = DiagnosisOptions.defaults();
        Requests requests = new Requests().request("GET /report", 1,
                repeat("select name from users where id = ?", 50), MILLI);
        Conclusion c = diagnosis.run(context(requests, options)).get(0);
        assertTrue(hasEvidence(c, "SQL Template"), "Must include SQL template");
        assertTrue(hasEvidence(c, "Endpoint"), "Must include endpoint");
        assertTrue(hasEvidence(c, "Max Executions in One Request"), "Must include max per-request repeats");
        assertTrue(hasEvidence(c, "Request Boundary Basis"), "Must state how request boundaries were derived");
        assertTrue(c.basis().contains("nplusone.minRepeats"),
                "Basis must cite threshold key: " + c.basis());
        assertTrue(c.title().contains("looks like N+1"),
                "Title phrasing must stay measured: " + c.title());
    }

    @Test
    void thresholdCanBeOverridden() {
        Requests requests = new Requests().request("GET /report", 1,
                repeat("select name from users where id = ?", 10), MILLI);
        assertTrue(diagnosis.run(context(requests, DiagnosisOptions.defaults())).isEmpty(),
                "10 repeats is below default 20");
        DiagnosisOptions loose = DiagnosisOptions.defaults().with("nplusone.minRepeats", 10);
        assertEquals(1, diagnosis.run(context(requests, loose)).size(),
                "Lowering threshold to 10 must report");
    }

    private static boolean hasEvidence(Conclusion c, String label) {
        return c.evidence().stream().anyMatch(e -> e.label().equals(label));
    }

    private static String evidenceOf(Conclusion c, String label) {
        return c.evidence().stream().filter(e -> e.label().equals(label))
                .map(Evidence::value).findFirst().orElse(null);
    }
}
