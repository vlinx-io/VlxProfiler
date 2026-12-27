package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;
import io.vlinx.profiler.snapshot.CpuSampleCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.StackTree;
import io.vlinx.profiler.snapshot.TestSnapshotFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static io.vlinx.profiler.snapshot.TestSnapshotFactory.METHOD_HANDLE;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.METHOD_MAIN;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.METHOD_PARSE;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.METHOD_QUERY;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.METHOD_READ;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.MS;
import static io.vlinx.profiler.snapshot.TestSnapshotFactory.THREAD_WORKER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HotSpotAnalyzerTest {

    @TempDir
    Path dir;

    private SnapshotReader reader;
    private HotSpotAnalyzer analyzer;
    private CpuSampleCursor samples;

    @BeforeEach
    void openSyntheticSnapshot() throws Exception {
        Path file = TestSnapshotFactory.writeCpuSnapshot(dir.resolve("cpu.vlxsnap"));
        reader = SnapshotReader.open(file);
        MethodTable methods = reader.methods();
        StackTree stacks = reader.stacks();
        analyzer = new HotSpotAnalyzer(methods, stacks);
        samples = reader.cpuSamples();
    }

    @AfterEach
    void closeSnapshot() throws Exception {
        if (reader != null) {
            reader.close();
        }
    }

    private static HotSpot pick(List<HotSpot> list, int key) {
        return list.stream().filter(h -> h.key() == key).findFirst().orElseThrow();
    }

    @Test
    void selfMetricOrdersDescendingBySelfTime() {
        List<HotSpot> hot = analyzer.analyze(samples, CallTreeOptions.defaults(), 0);
        assertEquals(5, hot.size());
        assertEquals(METHOD_QUERY, hot.get(0).key(), "query has highest self time (50ms)");
        assertEquals(50 * MS, hot.get(0).selfTime());
        assertEquals(METHOD_READ, hot.get(1).key());
        assertEquals(30 * MS, hot.get(1).selfTime());
        assertEquals(METHOD_PARSE, hot.get(2).key());
        assertEquals(20 * MS, hot.get(2).selfTime());
        assertEquals(METHOD_HANDLE, hot.get(3).key());
        assertEquals(5 * MS, hot.get(3).selfTime());
        assertEquals(METHOD_MAIN, hot.get(4).key(), "main has 0 self time and ranks last");
        assertEquals(0, hot.get(4).selfTime());
    }

    @Test
    void totalTimeAndSampleCountsMatchHandCalculatedValues() {
        List<HotSpot> hot = analyzer.analyze(samples, CallTreeOptions.defaults(), 0);
        assertEquals(105 * MS, pick(hot, METHOD_MAIN).totalTime());
        assertEquals(105 * MS, pick(hot, METHOD_HANDLE).totalTime());
        assertEquals(80 * MS, pick(hot, METHOD_QUERY).totalTime());
        assertEquals(20 * MS, pick(hot, METHOD_PARSE).totalTime());
        assertEquals(30 * MS, pick(hot, METHOD_READ).totalTime());

        assertEquals(5, pick(hot, METHOD_MAIN).sampleCount());
        assertEquals(3, pick(hot, METHOD_QUERY).sampleCount());
        assertEquals(1, pick(hot, METHOD_READ).sampleCount());

        assertEquals("com.example.Repo.query()", pick(hot, METHOD_QUERY).label());
    }

    @Test
    void totalMetricOrdersByTotalTimeAndBreaksTiesByAscendingKey() {
        List<HotSpot> hot = analyzer.analyze(samples,
                CallTreeOptions.defaults().metric(TimeMetric.TOTAL), 0);
        assertEquals(METHOD_MAIN, hot.get(0).key(), "main and handle tie at 105ms; lower key comes first");
        assertEquals(METHOD_HANDLE, hot.get(1).key());
        assertEquals(METHOD_QUERY, hot.get(2).key());
        assertEquals(METHOD_READ, hot.get(3).key());
        assertEquals(METHOD_PARSE, hot.get(4).key());
    }

    @Test
    void limitTruncatesTopResultsWhileNonPositiveReturnsAll() {
        List<HotSpot> hot = analyzer.analyze(samples, CallTreeOptions.defaults(), 2);
        assertEquals(2, hot.size());
        assertEquals(METHOD_QUERY, hot.get(0).key());
        assertEquals(METHOD_READ, hot.get(1).key());

        assertEquals(5, analyzer.analyze(samples, CallTreeOptions.defaults(), -1).size(),
                "negative limit returns all entries");
    }

    @Test
    void respectsThreadFilters() {
        List<HotSpot> hot = analyzer.analyze(samples,
                CallTreeOptions.defaults().threads(THREAD_WORKER), 0);
        assertEquals(70 * MS, pick(hot, METHOD_MAIN).totalTime());
        assertEquals(40 * MS, pick(hot, METHOD_QUERY).selfTime(), "only sample #3 hits query on top of worker thread");
        assertTrue(hot.stream().noneMatch(h -> h.key() == METHOD_PARSE), "parse runs only on main thread");
    }

    @Test
    void classLevelHotSpotsGroupMethodsByClass() {
        List<HotSpot> hot = analyzer.analyze(samples,
                CallTreeOptions.defaults().level(AggregationLevel.CLASS), 0);
        HotSpot top = hot.get(0);
        assertEquals("com.example.Repo", top.label());
        assertEquals(50 * MS, top.selfTime());
        assertEquals(80 * MS, top.totalTime());
    }

    @Test
    void packageLevelHotSpotsDeduplicateMultipleFramesFromSamePackagePerSample() {
        List<HotSpot> hot = analyzer.analyze(samples,
                CallTreeOptions.defaults().metric(TimeMetric.TOTAL), 0);
        List<HotSpot> byPackage = analyzer.analyze(samples,
                CallTreeOptions.defaults().level(AggregationLevel.PACKAGE)
                        .metric(TimeMetric.TOTAL), 0);
        assertEquals(3, byPackage.size(), "com.example, com.example.util, java.net");
        assertEquals("com.example", byPackage.get(0).label());
        assertEquals(105 * MS, byPackage.get(0).totalTime(),
                "App/Service/Repo share com.example and count once per sample");
        assertEquals(55 * MS, byPackage.get(0).selfTime());
        assertEquals(105 * MS, pick(hot, METHOD_MAIN).totalTime());
    }

    // ---------------- Reverse Call Tree (Backtrace) ----------------

    @Test
    void selfMetricBacktraceIncludesOnlyTopOfStackHits() {
        CallTree back = analyzer.backtrace(samples, CallTreeOptions.defaults(), METHOD_QUERY);
        assertEquals(3, back.nodeCount(), "query <- handle <- main");
        assertEquals(1, back.roots().length);

        int root = back.roots()[0];
        assertEquals(METHOD_QUERY, back.keyOf(root), "root is the target key");
        assertEquals(50 * MS, back.totalTime(root), "10ms from #0 plus 40ms from #3");

        int caller = back.firstChildOf(root);
        assertEquals(METHOD_HANDLE, back.keyOf(caller), "first child is immediate caller");
        assertEquals(50 * MS, back.totalTime(caller));

        int callerOfCaller = back.firstChildOf(caller);
        assertEquals(METHOD_MAIN, back.keyOf(callerOfCaller));
        assertEquals(50 * MS, back.totalTime(callerOfCaller));
        assertEquals(50 * MS, back.selfTime(callerOfCaller), "selfTime sits on terminal caller frame");
        assertEquals(-1, back.firstChildOf(callerOfCaller));
    }

    @Test
    void totalMetricBacktraceIncludesSamplesMatchingAnywhereOnStack() {
        CallTree back = analyzer.backtrace(samples,
                CallTreeOptions.defaults().metric(TimeMetric.TOTAL), METHOD_QUERY);
        int root = back.roots()[0];
        assertEquals(METHOD_QUERY, back.keyOf(root));
        assertEquals(80 * MS, back.totalTime(root), "includes sample #2 (30ms) where read sits above query");
        assertEquals(80 * MS, back.totalTime(back.firstChildOf(root)));
        assertEquals(80 * MS, back.totalTime());
    }

    @Test
    void backtraceOfLeafMethodProducesSingleCallerChain() {
        CallTree back = analyzer.backtrace(samples, CallTreeOptions.defaults(), METHOD_READ);
        assertEquals(4, back.nodeCount(), "read <- query <- handle <- main");
        assertEquals(30 * MS, back.totalTime(back.roots()[0]));
        assertEquals(3, back.depthOf(back.nodeCount() - 1));
    }

    @Test
    void backtraceDistinguishesSelfVersusTotalCallers() {
        // Under SELF, handle is on top only in sample #4 (5ms); under TOTAL, all 5 samples include handle (105ms)
        CallTree selfSide = analyzer.backtrace(samples, CallTreeOptions.defaults(), METHOD_HANDLE);
        assertEquals(5 * MS, selfSide.totalTime(selfSide.roots()[0]));

        CallTree totalSide = analyzer.backtrace(samples,
                CallTreeOptions.defaults().metric(TimeMetric.TOTAL), METHOD_HANDLE);
        assertEquals(105 * MS, totalSide.totalTime(totalSide.roots()[0]));
        assertEquals(2, totalSide.nodeCount(), "handle <- main");
    }

    @Test
    void backtraceRespectsThreadStateFilters() {
        CallTree back = analyzer.backtrace(samples,
                CallTreeOptions.defaults()
                        .metric(TimeMetric.TOTAL)
                        .threadStates(VlxFormat.THREAD_STATE_RUNNABLE),
                METHOD_QUERY);
        assertEquals(50 * MS, back.totalTime(back.roots()[0]), "30ms NET_IO sample is excluded");
    }

    @Test
    void backtraceOfUnknownKeyReturnsEmptyTree() {
        CallTree back = analyzer.backtrace(samples, CallTreeOptions.defaults(), 999);
        assertEquals(0, back.nodeCount());
        assertEquals(0, back.totalTime());
    }
}
