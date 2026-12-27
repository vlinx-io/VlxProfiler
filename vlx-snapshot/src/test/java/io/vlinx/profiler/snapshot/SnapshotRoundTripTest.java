package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static io.vlinx.profiler.snapshot.TestSnapshotFactory.MS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end write/read round-trip tests across all core snapshot sections. */
class SnapshotRoundTripTest {

    @TempDir
    Path tempDir;

    @Test
    void metadataAndHeaderRoundTrip() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("cpu.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            SnapshotMeta meta = r.meta();
            assertEquals(VlxFormat.FORMAT_VERSION_MAJOR, meta.versionMajor());
            assertEquals("21.0.1", meta.jvmVersion());
            assertEquals(4242, meta.pid());
            assertEquals("synthetic-app", meta.processName());
            assertEquals(1_000_000_000L, meta.baseNanos());
            assertEquals(10 * MS, meta.samplingIntervalNanos());
            assertFalse(meta.hasHeap(), "CPU-only snapshot should not set HAS_HEAP");
            assertFalse(meta.hasDataLoss());
        }
    }

    @Test
    void methodAndThreadTablesRoundTrip() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("cpu.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            MethodTable methods = r.methods();
            assertEquals(5, methods.size());
            assertEquals("com/example/App", methods.className(TestSnapshotFactory.METHOD_MAIN));
            assertEquals("main", methods.methodName(TestSnapshotFactory.METHOD_MAIN));
            assertEquals("([Ljava/lang/String;)V", methods.signature(TestSnapshotFactory.METHOD_MAIN));
            assertEquals("App.java", methods.sourceFile(TestSnapshotFactory.METHOD_MAIN));
            assertEquals("com.example", methods.packageName(TestSnapshotFactory.METHOD_MAIN));
            assertEquals("com.example.util", methods.packageName(TestSnapshotFactory.METHOD_PARSE));
            assertTrue(methods.isNative(TestSnapshotFactory.METHOD_READ));
            assertEquals("", methods.sourceFile(TestSnapshotFactory.METHOD_READ),
                    "Missing source file uses string-pool index 0 (empty string)");

            ThreadTable threads = r.threads();
            assertEquals(2, threads.size());
            assertEquals("main", threads.name(0));
            assertEquals(1002, threads.osThreadId(1));
            assertTrue(threads.isDaemon(1));
            assertFalse(threads.isVirtual(1));
            assertEquals(1, threads.findByName("worker-1"));
        }
    }

    @Test
    void cpuSampleTimestampsAndWeightsRoundTrip() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("cpu.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            CpuSampleCursor cpu = r.cpuSamples();
            assertEquals(5, cpu.size());
            // Delta-encoded timestamps must reconstruct back to absolute relative timestamps.
            assertArrayEquals(new long[]{10 * MS, 20 * MS, 30 * MS, 40 * MS, 50 * MS},
                    new long[]{cpu.timeAt(0), cpu.timeAt(1), cpu.timeAt(2), cpu.timeAt(3), cpu.timeAt(4)});
            assertEquals(105 * MS, cpu.totalWeight());
            assertEquals(VlxFormat.THREAD_STATE_NET_IO, cpu.threadStateAt(2));
            assertEquals(TestSnapshotFactory.THREAD_WORKER, cpu.threadIdAt(3));

            int n = 0;
            cpu.reset();
            while (cpu.next()) {
                n++;
                assertTrue(cpu.stackId() >= 0);
            }
            assertEquals(5, n);
        }
    }

    @Test
    void threadDumpsRoundTrip() throws IOException {
        Path file = TestSnapshotFactory.writeThreadDumpSnapshot(tempDir.resolve("dump.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            ThreadDumps dumps = r.threadDumps();
            assertEquals(2, dumps.count());
            assertFalse(dumps.label(0).isEmpty());
            assertFalse(dumps.label(1).isEmpty());
            assertNotEquals(dumps.label(0), dumps.label(1));

            ThreadDumps.Dump first = dumps.get(0);
            assertEquals(100 * MS, first.timeNanos());
            assertTrue(first.hasLocks());
            assertEquals(7, first.liveVirtualThreads());
            assertEquals(6, first.entries().size());

            // Three pool threads parked at identical stacks must share the same stackId for stack grouping
            ThreadDumps.Entry pool1 = first.entries().get(2);
            ThreadDumps.Entry pool3 = first.entries().get(4);
            assertEquals(pool1.stackId(), pool3.stackId());
            assertTrue(pool1.isDaemon());
            assertFalse(pool1.isVirtual());

            // main holds a monitor while worker is blocked waiting on that same monitor owned by main
            ThreadDumps.Entry main = first.entries().get(0);
            assertEquals(1, main.held().size());
            assertEquals(3, main.held().get(0).objectId());
            assertEquals(0, main.waitObjectId(), "main is not blocked on any monitor");

            ThreadDumps.Entry worker = first.entries().get(1);
            assertEquals(3, worker.waitObjectId());
            assertEquals(TestSnapshotFactory.THREAD_MAIN, worker.waitOwnerThreadId());
            assertEquals(VlxFormat.THREAD_STATE_BLOCKED, worker.state());
            assertTrue(worker.held().isEmpty());

            assertEquals(9, dumps.get(1).liveVirtualThreads());
        }
    }

    @Test
    void snapshotWithoutThreadDumpsReturnsEmptyDumps() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("cpu.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertFalse(r.hasSection(VlxFormat.SECTION_THREAD_DUMPS));
            assertEquals(0, r.threadDumps().count());
        }
    }

    @Test
    void allocSamplesRestoreTotalScaledBytes() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("cpu.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            AllocSampleCursor alloc = r.allocSamples();
            assertEquals(2, alloc.count());
            // 24 bytes * 100 + 40 bytes * 2 = 2480
            assertEquals(2480, alloc.totalScaledBytes());
            alloc.reset();
            alloc.next();
            assertEquals(24, alloc.size());
            assertEquals(100, alloc.scale());
            assertFalse(alloc.outsideTlab());
            alloc.next();
            assertTrue(alloc.outsideTlab());
        }
    }

    @Test
    void telemetryDeltaEncodingRoundTrips() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("cpu.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            TelemetrySeries tel = r.telemetry();
            assertTrue(tel.hasChannel(VlxFormat.TELEMETRY_HEAP_USED));
            assertArrayEquals(new long[]{100L << 20, 140L << 20, 90L << 20},
                    tel.valuesOf(VlxFormat.TELEMETRY_HEAP_USED));
            assertArrayEquals(new long[]{0, 10 * MS, 20 * MS},
                    tel.timesOf(VlxFormat.TELEMETRY_HEAP_USED));
            assertEquals(140L << 20, tel.maxOf(VlxFormat.TELEMETRY_HEAP_USED));
            // Stepwise lookup returns the latest sample at or before the queried timestamp without interpolation.
            assertEquals(140L << 20, tel.valueAt(VlxFormat.TELEMETRY_HEAP_USED, 15 * MS, -1));
            assertEquals(-1, tel.valueAt(VlxFormat.TELEMETRY_HEAP_USED, -5, -1));
            assertEquals(2, tel.pointCount(VlxFormat.TELEMETRY_THREAD_COUNT));
        }
    }

    @Test
    void probeEventsRoundTrip() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("probe.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            ProbeEventCursor probe = r.probeEvents();
            assertEquals(3, probe.count());

            probe.next();
            assertEquals(TestSnapshotFactory.PROBE_JDBC, probe.probeId());
            assertEquals(TestSnapshotFactory.THREAD_MAIN, probe.threadId());
            assertEquals(4 * MS, probe.durationNanos());
            assertEquals("select name from users where id = 42", probe.payload());
            assertEquals(0, probe.eventType());
            assertFalse(probe.threw());
            assertTrue(probe.stackId() >= 0);
            assertEquals(-1, probe.controlObjectId(), "No control object associated with this event");

            probe.next();
            assertEquals(TestSnapshotFactory.THREAD_WORKER, probe.threadId());
            assertEquals(1, probe.eventType(), "Event subtype is stored in the low 8 bits of flags");
            assertTrue(probe.threw());

            // Event 2 has FLAG_NO_STACK set with raw stackId 0; must decode as -1 rather than stack node 0.
            probe.next();
            assertFalse(probe.hasStackAt(2));
            assertEquals(-1, probe.stackId());

            assertEquals(12 * MS, probe.totalDurationNanos());
        }
    }

    @Test
    void controlObjectsRoundTripAndDetectLeaks() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("control.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            ControlObjectCursor c = r.controlObjects();
            assertEquals(2, c.count());
            assertEquals(1, c.leakedCount(), "One of the two JDBC connections was left unclosed");

            assertEquals("jdbc:h2:mem:demo", c.nameAt(0));
            assertFalse(c.isLeakedAt(0), "First connection was closed");
            assertEquals(30 * MS, c.closeNanosAt(0));
            assertEquals(25 * MS, c.aliveNanosAt(0, 1000 * MS), "Closed connection lifetime uses closeNanos");

            assertTrue(c.isLeakedAt(1), "Second connection remained open");
            assertEquals(-1, c.closeNanosAt(1), "Unclosed control object returns -1, not 0");
            assertEquals(TestSnapshotFactory.THREAD_WORKER, c.threadIdAt(1));
            assertTrue(c.openStackIdAt(1) >= 0, "Leaked control object should preserve open stack trace");
            // Unclosed object lifetime is measured up to the recording end timestamp
            assertEquals(992 * MS, c.aliveNanosAt(1, 1000 * MS));
        }
    }

    @Test
    void missingControlObjectsSectionReturnsEmptyCursor() throws IOException {
        Path file = tempDir.resolve("nocontrol.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.addThread("main", "main", 1, 0, 0);
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertEquals(0, r.controlObjects().count());
            assertEquals(0, r.controlObjects().leakedCount());
        }
    }

    @Test
    void probeSplitContextsRoundTrip() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("split.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            ProbeEventCursor probe = r.probeEvents();
            assertTrue(probe.hasSplits(), "Snapshot recorded probe splits");
            assertEquals("GET /orders/{}", probe.splitAt(0), "First SQL event ran inside GET /orders/{}");
            assertEquals("GET /orders/{}", probe.splitAt(1));
            assertEquals("", probe.splitAt(2), "Third event ran outside any HTTP endpoint");
        }
    }

    @Test
    void missingProbeSplitsSectionTreatsEventsAsUnsplit() throws IOException {
        // Legacy snapshots without section 19 must still parse section 16 with empty split contexts.
        Path file = tempDir.resolve("nosplit.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            int sql = w.internString("select 1");
            try (SnapshotWriter.SectionBuffer s = w.beginSection(VlxFormat.SECTION_PROBE_EVENTS)) {
                s.varint(5 * MS);
                s.varint(0);
                s.varint(0);
                s.varint(0);
                s.varint(2 * MS);
                s.varint(sql);
                s.varint(0);
                s.varint(0);
                s.endRecord();
            }
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            ProbeEventCursor probe = r.probeEvents();
            assertEquals(1, probe.count());
            assertEquals("select 1", probe.payloadAt(0));
            assertFalse(probe.hasSplits());
            assertEquals("", probe.splitAt(0));
        }
    }

    @Test
    void missingProbeEventsSectionReturnsEmptyCursor() throws IOException {
        Path file = tempDir.resolve("noprobe.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.addThread("main", "main", 1, 0, 0);
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertEquals(0, r.probeEvents().count());
        }
    }

    @Test
    void exceptionSitesRoundTripWithAggregatedCounts() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("exc.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            ExceptionSiteCursor sites = r.exceptionSites();
            assertEquals(2, sites.count());

            // 20,000 throws pre-aggregated into a single throw-site record
            assertEquals("java.lang.NumberFormatException", sites.exceptionClassAt(0));
            assertEquals("com.example.util.Json.parse", sites.throwSiteAt(0));
            assertEquals(42, sites.locationAt(0));
            assertEquals(20000, sites.countAt(0));
            assertEquals(0, sites.uncaughtCountAt(0));
            assertTrue(sites.stackIdAt(0) >= 0);

            // Uncaught site written with stackId -1 must decode as -1 rather than valid node 0
            assertEquals("java.lang.UnsupportedOperationException", sites.exceptionClassAt(1));
            assertEquals(3, sites.uncaughtCountAt(1));
            assertEquals(-1, sites.stackIdAt(1));

            assertEquals(20003, sites.totalCount());
        }
    }

    @Test
    void missingExceptionSitesSectionReturnsEmptyCursor() throws IOException {
        Path file = tempDir.resolve("noexc.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            w.setBaseNanos(0);
            w.addThread("main", "main", 1, 0, 0);
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertEquals(0, r.exceptionSites().count());
            assertEquals(0, r.exceptionSites().totalCount());
        }
    }

    @Test
    void gcEventsAndMonitorEventsRoundTrip() throws IOException {
        Path file = TestSnapshotFactory.writeCpuSnapshot(tempDir.resolve("cpu.vlxsnap"));
        try (SnapshotReader r = SnapshotReader.open(file)) {
            GcEventCursor gc = r.gcEvents();
            assertEquals(1, gc.count());
            gc.next();
            assertEquals("G1 Young Generation", gc.collectorName());
            assertEquals("Allocation Failure", gc.cause());
            assertEquals(50L << 20, gc.reclaimedBytes());
            assertFalse(gc.isFullGc());
            assertEquals(3 * MS, gc.totalPauseNanos());

            MonitorEventCursor mon = r.monitorEvents();
            assertEquals(1, mon.count());
            mon.next();
            assertEquals(TestSnapshotFactory.THREAD_WORKER, mon.threadId());
            assertEquals(TestSnapshotFactory.THREAD_MAIN, mon.ownerThreadId());
            assertEquals(2 * MS, mon.durationNanos());
        }
    }

    @Test
    void emptySnapshotOpensCleanly() throws IOException {
        Path file = tempDir.resolve("empty.vlxsnap");
        try (SnapshotWriter w = new SnapshotWriter(file)) {
            // Write nothing
        }
        try (SnapshotReader r = SnapshotReader.open(file)) {
            assertEquals(0, r.methods().size());
            assertEquals(0, r.cpuSamples().size());
            assertEquals(0, r.stacks().nodeCount());
            assertEquals(1, r.strings().size(), "String pool always contains index 0 empty string");
            assertEquals(null, r.heapGraph());
        }
    }
}
