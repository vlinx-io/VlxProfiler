package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.VlxFormat;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link OutlierAnalyzer} episode segmentation, duration distributions, and outlier ranking.
 */
class OutlierAnalyzerTest {

    private static final long MS = 1_000_000L;

    private static MethodOutlier find(List<MethodOutlier> list, String label) {
        return list.stream().filter(o -> o.label().equals(label)).findFirst().orElseThrow();
    }

    private static OutlierAnalyzer.Report analyze(CpuFixture f, CallTreeOptions options) {
        return new OutlierAnalyzer(f.methods(), f.stacks()).analyze(f.samples(), options, 0);
    }

    /**
     * Single thread sampled every 10 ms across 14 ticks:
     *
     * <pre>
     *   Tick   1  2  3  4  5  6  7  8  9 10 11 12 13 14
     *   spiky  *  .  *  .  *  *  *  *  *  *  *  *  *  *
     * </pre>
     *
     * Three episodes for {@code spiky}: 10 ms, 10 ms, 100 ms. Mean = 40 ms, max = 100 ms,
     * outlierFactor = (100 - 40) / 40 = 1.5.
     */
    private static CpuFixture spikyOnOneThread() {
        CpuFixture f = new CpuFixture();
        int main = f.method("app.Main.loop");
        int spiky = f.method("app.Spiky.call");
        int onlyMain = f.stack(main);
        int withSpiky = f.stack(main, spiky);

        int[] hasSpiky = {1, 0, 1, 0, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1};
        for (int i = 0; i < hasSpiky.length; i++) {
            f.sample((i + 1) * 10 * MS, 0, hasSpiky[i] == 1 ? withSpiky : onlyMain, 10 * MS);
        }
        return f;
    }

    @Test
    void consecutiveHitsFormOneEpisodeAndGapsStartNextEpisode() {
        OutlierAnalyzer.Report report = analyze(spikyOnOneThread(), CallTreeOptions.defaults());

        assertEquals(10 * MS, report.intervalNanos(), "Median weight determines sampling interval");
        assertEquals(80 * MS, report.gapNanos(), "Gaps over 8x interval break open episodes");

        MethodOutlier spiky = find(report.methods(), "app.Spiky.call()");
        assertEquals(3, spiky.episodes());
        assertEquals(12, spiky.samples(), "Hit on 12 of 14 ticks");
        assertEquals(120 * MS, spiky.totalNanos());
        assertEquals(100 * MS, spiky.maxNanos());
        assertEquals(10 * MS, spiky.minNanos());
        assertEquals(40.0 * MS, spiky.meanNanos(), 0.001);
        assertEquals(1.5, spiky.outlierFactor(), 1e-9);
    }

    @Test
    void methodAlwaysOnStackHasSingleEpisodeAndZeroOutlierFactor() {
        OutlierAnalyzer.Report report = analyze(spikyOnOneThread(), CallTreeOptions.defaults());
        MethodOutlier main = find(report.methods(), "app.Main.loop()");
        assertEquals(1, main.episodes(), "main stayed on stack across all 14 ticks");
        assertEquals(140 * MS, main.maxNanos());
        assertEquals(0.0, main.outlierFactor(), 1e-9, "Single episode cannot exhibit outlier spread");
    }

    @Test
    void sortsByOutlierFactorDescendingRankingSporadicStallsFirst() {
        CpuFixture f = new CpuFixture();
        int main = f.method("app.Main.loop");
        int spiky = f.method("app.Spiky.call");
        int even = f.method("app.Even.call");
        int onlyMain = f.stack(main);
        int withSpiky = f.stack(main, spiky);
        int withEven = f.stack(main, even);

        // Thread 0: spiky with 10 / 10 / 100 ms episodes
        int[] hasSpiky = {1, 0, 1, 0, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1};
        for (int i = 0; i < hasSpiky.length; i++) {
            f.sample((i + 1) * 10 * MS, 0, hasSpiky[i] == 1 ? withSpiky : onlyMain, 10 * MS);
        }
        // Thread 1: even with six uniform 10 ms episodes
        int[] hasEven = {1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0};
        for (int i = 0; i < hasEven.length; i++) {
            f.sample((i + 1) * 10 * MS, 1, hasEven[i] == 1 ? withEven : onlyMain, 10 * MS);
        }

        List<MethodOutlier> list = analyze(f, CallTreeOptions.defaults()).methods();
        assertEquals("app.Spiky.call()", list.get(0).label(),
                "Sporadic stall ranks first");
        assertEquals(0.0, find(list, "app.Even.call()").outlierFactor(), 1e-9);
        assertEquals(6, find(list, "app.Even.call()").episodes());
    }

    @Test
    void separatesEpisodesAcrossThreads() {
        CpuFixture f = new CpuFixture();
        int main = f.method("app.Main.loop");
        int shared = f.method("app.Shared.call");
        int s = f.stack(main, shared);
        // Interleaved samples from two threads; each thread has one 20 ms episode.
        f.sample(10 * MS, 0, s, 10 * MS);
        f.sample(11 * MS, 1, s, 10 * MS);
        f.sample(20 * MS, 0, s, 10 * MS);
        f.sample(21 * MS, 1, s, 10 * MS);

        MethodOutlier o = find(analyze(f, CallTreeOptions.defaults()).methods(), "app.Shared.call()");
        assertEquals(2, o.episodes(), "One episode per thread");
        assertEquals(20 * MS, o.maxNanos());
    }

    @Test
    void samplingGapBreaksContinuousEpisode() {
        CpuFixture f = new CpuFixture();
        int main = f.method("app.Main.loop");
        int m = f.method("app.Gap.call");
        int s = f.stack(main, m);
        f.sample(10 * MS, 0, s, 10 * MS);
        f.sample(20 * MS, 0, s, 10 * MS);
        // 5-second sampling gap breaks the episode rather than merging across missing ticks.
        f.sample(5020 * MS, 0, s, 10 * MS);

        MethodOutlier o = find(analyze(f, CallTreeOptions.defaults()).methods(), "app.Gap.call()");
        assertEquals(2, o.episodes());
        assertEquals(20 * MS, o.maxNanos());
    }

    @Test
    void recursiveFramesCountOncePerSampleTick() {
        CpuFixture f = new CpuFixture();
        int main = f.method("app.Main.loop");
        int fib = f.method("app.Fib.calc");
        int s = f.stack(main, fib, fib, fib);
        f.sample(10 * MS, 0, s, 10 * MS);
        f.sample(20 * MS, 0, s, 10 * MS);

        MethodOutlier o = find(analyze(f, CallTreeOptions.defaults()).methods(), "app.Fib.calc()");
        assertEquals(1, o.episodes());
        assertEquals(20 * MS, o.totalNanos(), "Three recursive frames on one stack count once per tick");
        assertEquals(2, o.samples());
    }

    @Test
    void histogramBucketsByPowersOfTwoOfInterval() {
        OutlierAnalyzer.Report report = analyze(spikyOnOneThread(), CallTreeOptions.defaults());
        MethodOutlier spiky = find(report.methods(), "app.Spiky.call()");
        long[] h = spiky.histogram();
        assertEquals(OutlierAnalyzer.BUCKETS, h.length);
        assertEquals(2, h[0], "Two 10 ms episodes fall in bucket 0 ([1x, 2x) interval)");
        assertEquals(1, h[3], "100 ms (10x interval) falls in bucket 3 ([8x, 16x) interval)");
        long sum = 0;
        for (long c : h) {
            sum += c;
        }
        assertEquals(spiky.episodes(), sum, "Every episode must land in a bucket");
    }

    @Test
    void threadStateFilterControlsCpuVersusWallClockDuration() {
        CpuFixture f = new CpuFixture();
        int main = f.method("app.Main.loop");
        int io = f.method("app.Io.read");
        int s = f.stack(main, io);
        f.sample(10 * MS, 0, s, 10 * MS);
        f.sample(20 * MS, 0, s, 10 * MS, VlxFormat.THREAD_STATE_NET_IO);
        f.sample(30 * MS, 0, s, 10 * MS);

        CallTreeOptions runnable = CallTreeOptions.defaults()
                .threadStates(VlxFormat.THREAD_STATE_RUNNABLE);
        MethodOutlier cpuOnly = find(analyze(f, runnable).methods(), "app.Io.read()");
        assertEquals(20 * MS, cpuOnly.totalNanos(), "Network I/O wait is excluded from runnable-only CPU time");

        MethodOutlier wall = find(analyze(f, CallTreeOptions.defaults()).methods(), "app.Io.read()");
        assertEquals(1, wall.episodes());
        assertEquals(30 * MS, wall.totalNanos());
    }

    @Test
    void viewFilterSelectsRowsWithoutAlteringMetrics() {
        CpuFixture f = spikyOnOneThread();
        OutlierAnalyzer.Report report = new OutlierAnalyzer(f.methods(), f.stacks())
                .analyze(f.samples(), CallTreeOptions.defaults(), 0,
                        ViewFilter.of(ViewFilter.Mode.ENDS_WITH, "spiky.call()"));
        assertEquals(1, report.methods().size());
        assertEquals(1.5, report.methods().get(0).outlierFactor(), 1e-9);
    }

    @Test
    void appliesMethodFilterConsistently() {
        CpuFixture f = spikyOnOneThread();
        CallTreeOptions options = CallTreeOptions.defaults().methodFilter(
                MethodFilter.parse("ignored:app.Spiky"));
        List<MethodOutlier> list = analyze(f, options).methods();
        assertTrue(list.stream().noneMatch(o -> o.label().startsWith("app.Spiky")),
                "Ignored methods must not appear in Outliers");
    }

    @Test
    void preservesStatsAcrossInternalCapacityExpansion() {
        // Initial table capacity is 64 slots; verify resizing across 200 distinct methods.
        CpuFixture f = new CpuFixture();
        int main = f.method("app.Main.loop");
        int count = 200;
        for (int i = 0; i < count; i++) {
            int m = f.method("app.pkg" + i + ".Class" + i + ".run");
            f.sample((i * 4L + 1) * 10 * MS, 0, f.stack(main, m), 10 * MS);
            f.sample((i * 4L + 2) * 10 * MS, 0, f.stack(main), 10 * MS);
            f.sample((i * 4L + 3) * 10 * MS, 0, f.stack(main, m), 10 * MS);
            f.sample((i * 4L + 4) * 10 * MS, 0, f.stack(main), 10 * MS);
        }

        List<MethodOutlier> list = analyze(f, CallTreeOptions.defaults()).methods();
        assertEquals(count + 1, list.size(), "All methods must be present");
        for (int i = 0; i < count; i++) {
            MethodOutlier o = find(list, "app.pkg" + i + ".Class" + i + ".run()");
            assertEquals(2, o.episodes(), "Episode count for method " + i);
            assertEquals(2, o.samples());
            assertEquals(20 * MS, o.totalNanos());
        }
    }

    @Test
    void handlesEmptySampleCursorGracefully() {
        OutlierAnalyzer.Report report = analyze(new CpuFixture(), CallTreeOptions.defaults());
        assertEquals(0, report.totalEpisodes());
        assertTrue(report.methods().isEmpty());
    }
}
