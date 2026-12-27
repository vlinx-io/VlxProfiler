package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cache performance acceptance benchmark: reopening a large snapshot from {@link DominatorTreeCache}
 * must list top retained objects at least an order of magnitude faster than computing from scratch.
 *
 * <p>Disabled by default because synthesizing a ~1.5 GB snapshot and computing its Dominator Tree
 * takes 1-2 minutes. Trigger manually via:
 *
 * <pre>{@code mvn -pl vlx-engine -Pcacheperf test}</pre>
 *
 * <p>Defaults to 30 million objects (above the disk-spilling threshold); pass
 * {@code -Dvlx.test.cacheperf.objects=N} to run a smaller scale smoke test.
 */
@Tag("cacheperf")
class DominatorTreeCachePerfTest {

    private static final int OBJECT_COUNT = Integer.getInteger(
            "vlx.test.cacheperf.objects", 30_000_000);
    private static final int FANOUT = 8;
    private static final int CROSS_REFS = 2;

    @TempDir
    Path tempDir;

    /** Captures elapsed time and results for opening a snapshot and querying top-100 dominators. */
    private record Round(long millis, boolean fromCache, int[] top, long totalReachable,
                         String phases) {
    }

    private Round openAndListTop(Path file) throws IOException {
        long start = System.nanoTime();
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            try (DominatorTree dom = DominatorTreeCache.open(graph, file, StorageMode.AUTO,
                    RetainedOptions.STRONG_ONLY)) {
                int[] top = dom.topDominators(100);
                long millis = (System.nanoTime() - start) / 1_000_000;
                return new Round(millis, dom.fromCache(), top, dom.totalReachableSize(),
                        dom.phaseReport());
            }
        }
    }

    @Test
    void secondOpenIsAtLeastTenTimesFaster() throws IOException {
        Path file = tempDir.resolve("cacheperf.vlxsnap");
        long writeStart = System.nanoTime();
        SyntheticHeap.write(file, OBJECT_COUNT, FANOUT, CROSS_REFS, 20260825L, true);
        long writeMillis = (System.nanoTime() - writeStart) / 1_000_000;
        long snapshotBytes = Files.size(file);

        Round first = openAndListTop(file);
        assertFalse(first.fromCache(), "first open must compute from scratch");

        long cacheBytes = DominatorTreeCache.sizeOf(file, RetainedOptions.STRONG_ONLY);
        assertTrue(cacheBytes > 0, "cache file must be written after first open");

        Round second = openAndListTop(file);
        assertTrue(second.fromCache(), "second open must hit cache");

        assertArrayEquals(first.top(), second.top(), "top 100 dominators must match");
        assertEquals(first.totalReachable(), second.totalReachable(), "total reachable size must match");

        System.out.printf("""
                        [Cache Perf] %,d objects, %,d edges
                          Write snapshot %,8d ms (%,d bytes)
                          First open     %,8d ms (computed and cached)
                        %s  Second open    %,8d ms (loaded from cache)
                        %s  Cache file     %,d bytes (%.1f%% of snapshot)
                          Speedup        %.1fx
                        %n""",
                OBJECT_COUNT, SyntheticHeap.totalRefCount(OBJECT_COUNT, CROSS_REFS),
                writeMillis, snapshotBytes,
                first.millis(), first.phases(),
                second.millis(), second.phases(),
                cacheBytes, 100.0 * cacheBytes / snapshotBytes,
                (double) first.millis() / Math.max(1, second.millis()));

        assertTrue(second.millis() * 10 <= first.millis(), String.format(
                "second open must be >=10x faster: first %,d ms, second %,d ms",
                first.millis(), second.millis()));
    }

    /**
     * Verifies sampled content hashing on snapshots larger than {@code SnapshotFingerprint}'s
     * 64 MB full-hash threshold (~200+ MB for 6M objects) by mutating a trailing byte while
     * keeping size and mtime unchanged.
     */
    @Test
    void sampledFingerprintDetectsModificationInLargeSnapshot() throws IOException {
        Path file = tempDir.resolve("invalidate.vlxsnap");
        SyntheticHeap.write(file, 6_000_000, FANOUT, CROSS_REFS, 20260825L, true);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTreeCache.open(reader.heapGraph(), file, StorageMode.AUTO,
                    RetainedOptions.STRONG_ONLY).close();
        }
        assertEquals(DominatorTreeCache.CacheState.HIT,
                DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());

        long size = Files.size(file);
        assertTrue(size > (64L << 20), "snapshot must exceed 64 MB full-hash threshold, actual " + size + " bytes");
        var mtime = Files.getLastModifiedTime(file);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1).order(ByteOrder.LITTLE_ENDIAN);
            one.put(0, (byte) 0x5A);
            ch.write(one, size - 3);
        }
        Files.setLastModifiedTime(file, mtime);
        assertEquals(size, Files.size(file), "size unchanged");
        assertEquals(mtime, Files.getLastModifiedTime(file), "mtime unchanged");

        DominatorTreeCache.Lookup lookup =
                DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY);
        assertEquals(DominatorTreeCache.CacheState.SNAPSHOT_CHANGED, lookup.state());
        System.out.printf("[Cache Perf] %,d-byte snapshot 1-byte edit with identical size and mtime: %s%n",
                size, lookup);
    }
}
