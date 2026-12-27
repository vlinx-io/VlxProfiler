package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Computes the Dominator Tree and top-100 retained objects on a 100-million-object,
 * 300-million-reference heap within a 4 GB JVM heap.
 *
 * <p>This is the acceptance test for sharded off-heap/disk-spilled heap analysis: before disk
 * spilling, work arrays lived entirely on the JVM heap, requiring 2 GB for the Dominator Tree
 * alone and inevitably running out of memory once predecessor tables were added.
 *
 * <p>Disabled by default because synthesizing a ~5 GB snapshot and running full analysis takes
 * over ten minutes. Trigger manually via:
 *
 * <pre>{@code mvn -pl vlx-engine -Pbigheap test}</pre>
 *
 * <p>The {@code bigheap} profile in {@code vlx-engine/pom.xml} runs only this tag and caps the
 * JVM heap at {@code -Xmx4g}, which is part of the acceptance requirement itself.
 *
 * <p>Both the snapshot (~4.8 GB) and spilled index files (~4 GB peak) are created under
 * {@link TempDir} and cleaned up afterwards; ensure at least 15 GB of free disk space before
 * running.
 */
@Tag("bigheap")
class BigHeapDominatorTreeTest {

    /**
     * Number of objects (100 million by default). Pass {@code -Dvlx.test.bigheap.objects=N}
     * to run a smaller smoke test first.
     */
    private static final int OBJECT_COUNT = Integer.getInteger(
            "vlx.test.bigheap.objects", 100_000_000);
    /** Spanning-tree branching factor. An 8-ary tree holds 100M objects in 9 levels. */
    private static final int FANOUT = 8;
    /** Extra cross-reference edges per object, bringing total edges to 300M - 1. */
    private static final int CROSS_REFS = 2;
    /** Maximum allowed time for Dominator Tree computation plus top-100 query. */
    private static final long TIME_LIMIT_MILLIS = 10 * 60 * 1000L;

    @TempDir
    Path tempDir;

    @Test
    void computesDominatorTreeAndTop100For100MillionObjectsWithin4GbHeap() throws IOException {
        ResidentMemoryWatch watch = ResidentMemoryWatch.start();
        try {
            long writeStart = System.nanoTime();
            Path file = tempDir.resolve("bigheap.vlxsnap");
            SyntheticHeap.write(file, OBJECT_COUNT, FANOUT, CROSS_REFS, 20260818L);
            long writeMillis = (System.nanoTime() - writeStart) / 1_000_000;
            long fileBytes = Files.size(file);

            try (SnapshotReader reader = SnapshotReader.open(file)) {
                HeapGraph graph = reader.heapGraph();
                assertEquals(OBJECT_COUNT, graph.objectCount(), "object count");
                assertEquals(SyntheticHeap.totalRefCount(OBJECT_COUNT, CROSS_REFS),
                        graph.refCount(), "reference edge count");

                long computeStart = System.nanoTime();
                try (DominatorTree dom = DominatorTree.compute(graph)) {
                    long computeMillis = (System.nanoTime() - computeStart) / 1_000_000;

                    long topStart = System.nanoTime();
                    int[] top = dom.topDominators(100);
                    long topMillis = (System.nanoTime() - topStart) / 1_000_000;

                    long expectedTotal = SyntheticHeap.totalShallowSize(OBJECT_COUNT);
                    System.out.printf("""
                                    [BigHeap DominatorTree] %,d objects, %,d edges, snapshot %,.2f GB
                                      Write snapshot       %,8d ms
                                      DominatorTree total  %,8d ms (CHK passes: %d)
                                    %s  Top 100 query        %,8d ms
                                      Reachable bytes      %,d bytes
                                      Work arrays          %s
                                      Peak process RSS     %,.2f GB (JVM max heap %,.2f GB, peak heap %,.2f GB)
                                    %n""",
                            OBJECT_COUNT, graph.refCount(), fileBytes / 1024.0 / 1024 / 1024,
                            writeMillis, computeMillis, dom.iterationPasses(),
                            dom.phaseReport(), topMillis,
                            dom.totalReachableSize(), dom.storageSummary(),
                            watch.peakResidentBytes() / 1024.0 / 1024 / 1024,
                            Runtime.getRuntime().maxMemory() / 1024.0 / 1024 / 1024,
                            watch.peakHeapBytes() / 1024.0 / 1024 / 1024);

                    assertTrue(dom.spilling(), "100M objects must run in disk-spilling mode");
                    assertEquals(OBJECT_COUNT, dom.reachableCount(),
                            "spanning tree guarantees all objects are reachable from object 0");
                    assertEquals(expectedTotal, dom.totalReachableSize(), "total reachable size");
                    assertEquals(expectedTotal, dom.retainedSize(0), "single root retains the entire heap");
                    assertEquals(100, top.length);
                    assertEquals(0, top[0], "root must have the largest retained size");
                    for (int i = 1; i < top.length; i++) {
                        assertTrue(dom.retainedSize(top[i - 1]) >= dom.retainedSize(top[i]),
                                "top 100 must be sorted in descending order");
                    }
                    assertTrue(computeMillis + topMillis < TIME_LIMIT_MILLIS,
                            "Dominator Tree computation plus top-100 query took "
                                    + (computeMillis + topMillis) + " ms, exceeding 10 minutes");
                }
            }
        } finally {
            watch.stop();
        }
    }

    /**
     * Samples the process resident set size (RSS).
     *
     * <p>{@code Runtime.totalMemory()} is insufficient once work arrays spill to disk because page
     * caches and memory-mapped files live outside the JVM heap; OS-reported RSS reflects the true
     * physical memory footprint of the process.
     */
    private static final class ResidentMemoryWatch {

        private final Thread thread;
        private volatile boolean running = true;
        private volatile long peakResidentKb;
        private volatile long peakHeapBytes;

        private ResidentMemoryWatch() {
            this.thread = new Thread(this::loop, "rss-watch");
            this.thread.setDaemon(true);
        }

        static ResidentMemoryWatch start() {
            ResidentMemoryWatch watch = new ResidentMemoryWatch();
            watch.thread.start();
            return watch;
        }

        private void loop() {
            while (running) {
                peakResidentKb = Math.max(peakResidentKb, readResidentKb());
                Runtime runtime = Runtime.getRuntime();
                peakHeapBytes = Math.max(peakHeapBytes,
                        runtime.totalMemory() - runtime.freeMemory());
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        private static long readResidentKb() {
            try {
                Process process = new ProcessBuilder("ps", "-o", "rss=", "-p",
                        String.valueOf(ProcessHandle.current().pid()))
                        .redirectErrorStream(true)
                        .start();
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line = reader.readLine();
                    return line == null || line.isBlank() ? 0 : Long.parseLong(line.trim());
                }
            } catch (IOException | NumberFormatException e) {
                return 0;
            }
        }

        long peakResidentBytes() {
            return peakResidentKb * 1024;
        }

        long peakHeapBytes() {
            return peakHeapBytes;
        }

        void stop() {
            running = false;
            thread.interrupt();
        }
    }
}
