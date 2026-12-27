package io.vlinx.profiler.engine;

import io.vlinx.profiler.engine.store.StorageMode;
import io.vlinx.profiler.snapshot.HeapGraph;
import io.vlinx.profiler.snapshot.SnapshotReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link DominatorTreeCache}: bit-for-bit equivalence with freshly computed trees and
 * reliable invalidation across snapshot edits, version upgrades, option changes, and truncation.
 */
class DominatorTreeCacheTest {

    @TempDir
    Path tempDir;

    private static final int OBJECT_COUNT = 200_000;

    private Path writeHeap(long seed) throws IOException {
        Path file = tempDir.resolve("cache.vlxsnap");
        SyntheticHeap.write(file, OBJECT_COUNT, 8, 2, seed);
        return file;
    }

    @Test
    void loadedTreeMatchesComputedTreeBitForBit() throws IOException {
        Path file = writeHeap(20260825L);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();

            assertEquals(DominatorTreeCache.CacheState.ABSENT,
                    DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());

            try (DominatorTree computed = DominatorTreeCache.open(graph, file,
                    StorageMode.HEAP, RetainedOptions.STRONG_ONLY)) {
                assertFalse(computed.fromCache(), "first open must compute from scratch");
                assertEquals(DominatorTreeCache.CacheState.HIT,
                        DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state(),
                        "cache file should exist after first open");

                // Both HEAP and DISK storage modes must load the cache identically.
                for (StorageMode mode : new StorageMode[]{StorageMode.HEAP, StorageMode.DISK}) {
                    try (DominatorTree loaded = DominatorTreeCache.load(graph, file, mode,
                            RetainedOptions.STRONG_ONLY)) {
                        assertNotNull(loaded, "should load in " + mode + " mode");
                        assertTrue(loaded.fromCache());
                        assertEquals(computed.reachableCount(), loaded.reachableCount());
                        assertEquals(computed.totalReachableSize(), loaded.totalReachableSize());
                        assertEquals(computed.iterationPasses(), loaded.iterationPasses());
                        for (int oid = 0; oid < OBJECT_COUNT; oid++) {
                            if (computed.idomOf(oid) != loaded.idomOf(oid)) {
                                throw new AssertionError(mode + " mode, object " + oid
                                        + " idom: computed " + computed.idomOf(oid)
                                        + ", cached " + loaded.idomOf(oid));
                            }
                            if (computed.retainedSize(oid) != loaded.retainedSize(oid)) {
                                throw new AssertionError(mode + " mode, object " + oid
                                        + " retainedSize: computed " + computed.retainedSize(oid)
                                        + ", cached " + loaded.retainedSize(oid));
                            }
                        }
                        // Child index is rebuilt lazily after cache load and must also match.
                        org.junit.jupiter.api.Assertions.assertArrayEquals(
                                computed.topDominators(50), loaded.topDominators(50));
                        org.junit.jupiter.api.Assertions.assertArrayEquals(
                                computed.childrenOf(0), loaded.childrenOf(0));
                        assertEquals(computed.childCountOf(1000), loaded.childCountOf(1000));
                    }
                }
            }
        }
    }

    @Test
    void preservesUnreachableObjectsInDiskModeCache() throws IOException {
        // Softly reachable objects remain unwritten (0) in sparse disk-spilled retained vectors.
        Path file = tempDir.resolve("strength.vlxsnap");
        StrengthHeap.write(file);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            try (DominatorTree computed = DominatorTreeCache.open(graph, file,
                    StorageMode.DISK, RetainedOptions.STRONG_ONLY);
                 DominatorTree loaded = DominatorTreeCache.load(graph, file,
                         StorageMode.DISK, RetainedOptions.STRONG_ONLY)) {
                assertNotNull(loaded);
                for (int oid = 0; oid < graph.objectCount(); oid++) {
                    assertEquals(computed.idomOf(oid), loaded.idomOf(oid), "object " + oid);
                    assertEquals(computed.retainedSize(oid), loaded.retainedSize(oid),
                            "object " + oid);
                }
                assertFalse(loaded.isReachable(StrengthHeap.SOFT_PAYLOAD));
                assertEquals(0, loaded.retainedSize(StrengthHeap.SOFT_PAYLOAD));
            }
        }
    }

    @Test
    void cachesDistinctReferenceStrengthOptionsIndependently() throws IOException {
        Path file = tempDir.resolve("strength.vlxsnap");
        StrengthHeap.write(file);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();

            try (DominatorTree strong = DominatorTreeCache.open(graph, file,
                    StorageMode.HEAP, RetainedOptions.STRONG_ONLY);
                 DominatorTree all = DominatorTreeCache.open(graph, file,
                         StorageMode.HEAP, RetainedOptions.ALL)) {
                assertFalse(strong.fromCache());
                assertFalse(all.fromCache());
            }

            // Both cache files coexist without overwriting each other.
            assertEquals(DominatorTreeCache.CacheState.HIT,
                    DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());
            assertEquals(DominatorTreeCache.CacheState.HIT,
                    DominatorTreeCache.inspect(file, RetainedOptions.ALL).state());

            try (DominatorTree strong = DominatorTreeCache.load(graph, file,
                    StorageMode.HEAP, RetainedOptions.STRONG_ONLY);
                 DominatorTree all = DominatorTreeCache.load(graph, file,
                         StorageMode.HEAP, RetainedOptions.ALL)) {
                assertEquals(0, strong.retainedSize(StrengthHeap.SOFT_PAYLOAD));
                assertEquals(StrengthHeap.SOFT_BYTES, all.retainedSize(StrengthHeap.SOFT_PAYLOAD));
            }

            // Uncomputed option masks remain absent.
            assertEquals(DominatorTreeCache.CacheState.ABSENT,
                    DominatorTreeCache.inspect(file,
                            RetainedOptions.STRONG_ONLY.withWeak(true)).state());
        }
    }

    @Test
    void detectsInPlaceSnapshotByteModificationViaContentHash() throws IOException {
        Path file = writeHeap(20260825L);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTreeCache.open(reader.heapGraph(), file, StorageMode.HEAP,
                    RetainedOptions.STRONG_ONLY).close();
        }
        assertEquals(DominatorTreeCache.CacheState.HIT,
                DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());

        // Modify a single interior byte while preserving file size and mtime to exercise content hashing.
        long size = Files.size(file);
        FileTime mtime = Files.getLastModifiedTime(file);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            one.put(0, (byte) 0x7E);
            ch.write(one, size / 2);
        }
        Files.setLastModifiedTime(file, mtime);
        assertEquals(size, Files.size(file), "size unchanged");
        assertEquals(mtime, Files.getLastModifiedTime(file), "mtime unchanged");

        DominatorTreeCache.Lookup lookup =
                DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY);
        assertEquals(DominatorTreeCache.CacheState.SNAPSHOT_CHANGED, lookup.state());
        System.out.println("[Cache Invalidation] 1-byte edit with identical size and mtime: " + lookup);
    }

    @Test
    void detectsReExportedSnapshotAndRecomputes() throws IOException {
        Path file = writeHeap(20260825L);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            DominatorTreeCache.open(reader.heapGraph(), file, StorageMode.HEAP,
                    RetainedOptions.STRONG_ONLY).close();
        }
        assertEquals(DominatorTreeCache.CacheState.HIT,
                DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());

        Files.delete(file);
        SyntheticHeap.write(file, OBJECT_COUNT + 64, 8, 2, 20260825L);

        DominatorTreeCache.Lookup lookup =
                DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY);
        assertEquals(DominatorTreeCache.CacheState.SNAPSHOT_CHANGED, lookup.state());
        System.out.println("[Cache Invalidation] Snapshot re-exported: " + lookup);

        // Reopening recomputes and refreshes the cache with the new object count.
        try (SnapshotReader reader = SnapshotReader.open(file);
             DominatorTree tree = DominatorTreeCache.open(reader.heapGraph(), file,
                     StorageMode.HEAP, RetainedOptions.STRONG_ONLY)) {
            assertFalse(tree.fromCache());
            assertEquals(OBJECT_COUNT + 64, tree.objectCount());
        }
        assertEquals(DominatorTreeCache.CacheState.HIT,
                DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());
    }

    @Test
    void detectsVersionMismatchAndRecomputes() throws IOException {
        Path file = tempDir.resolve("strength.vlxsnap");
        StrengthHeap.write(file);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            DominatorTreeCache.open(graph, file, StorageMode.HEAP,
                    RetainedOptions.STRONG_ONLY).close();
            assertEquals(DominatorTreeCache.CacheState.HIT,
                    DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());

            // Patch algorithm version (offset 12) and format version (offset 8) to simulate an engine upgrade.
            Path cacheFile = DominatorTreeCache.fileOf(file, RetainedOptions.STRONG_ONLY);
            patchInt(cacheFile, 12, DominatorTreeCache.ALGORITHM_VERSION + 1);

            DominatorTreeCache.Lookup lookup =
                    DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY);
            assertEquals(DominatorTreeCache.CacheState.VERSION_MISMATCH, lookup.state());
            assertNull(DominatorTreeCache.load(graph, file, StorageMode.HEAP,
                    RetainedOptions.STRONG_ONLY), "mismatched version must not load");
            System.out.println("[Cache Invalidation] Algorithm version mismatch: " + lookup);

            // open() treats version mismatch as a miss, recomputes, and overwrites the stale file.
            try (DominatorTree tree = DominatorTreeCache.open(graph, file, StorageMode.HEAP,
                    RetainedOptions.STRONG_ONLY)) {
                assertFalse(tree.fromCache(), "version mismatch must trigger recomputation");
            }
            assertEquals(DominatorTreeCache.CacheState.HIT,
                    DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());

            patchInt(cacheFile, 8, DominatorTreeCache.FORMAT_VERSION + 1);
            assertEquals(DominatorTreeCache.CacheState.VERSION_MISMATCH,
                    DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());
        }
    }

    @Test
    void rejectsTruncatedCacheFile() throws IOException {
        Path file = tempDir.resolve("strength.vlxsnap");
        StrengthHeap.write(file);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            DominatorTreeCache.open(graph, file, StorageMode.HEAP,
                    RetainedOptions.STRONG_ONLY).close();

            Path cacheFile = DominatorTreeCache.fileOf(file, RetainedOptions.STRONG_ONLY);
            try (FileChannel ch = FileChannel.open(cacheFile, StandardOpenOption.WRITE)) {
                ch.truncate(Files.size(cacheFile) - 4);
            }
            DominatorTreeCache.Lookup lookup =
                    DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY);
            assertEquals(DominatorTreeCache.CacheState.BROKEN, lookup.state());
            assertNull(DominatorTreeCache.load(graph, file, StorageMode.HEAP,
                    RetainedOptions.STRONG_ONLY));
            System.out.println("[Cache Invalidation] Truncated file: " + lookup);
        }
    }

    @Test
    void disablingCacheSkipsReadsAndWrites() throws IOException {
        Path file = tempDir.resolve("strength.vlxsnap");
        StrengthHeap.write(file);
        String old = System.getProperty(DominatorTreeCache.CACHE_SWITCH_PROPERTY);
        System.setProperty(DominatorTreeCache.CACHE_SWITCH_PROPERTY, "off");
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            assertEquals(DominatorTreeCache.CacheState.DISABLED,
                    DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());
            try (DominatorTree tree = DominatorTreeCache.open(graph, file, StorageMode.HEAP,
                    RetainedOptions.STRONG_ONLY)) {
                assertFalse(tree.fromCache());
            }
            assertFalse(Files.exists(DominatorTreeCache.directoryOf(file)), "cache directory must not be created");
        } finally {
            if (old == null) {
                System.clearProperty(DominatorTreeCache.CACHE_SWITCH_PROPERTY);
            } else {
                System.setProperty(DominatorTreeCache.CACHE_SWITCH_PROPERTY, old);
            }
        }
    }

    @Test
    void explicitInvalidationDeletesCacheFiles() throws IOException {
        Path file = tempDir.resolve("strength.vlxsnap");
        StrengthHeap.write(file);
        try (SnapshotReader reader = SnapshotReader.open(file)) {
            HeapGraph graph = reader.heapGraph();
            DominatorTreeCache.open(graph, file, StorageMode.HEAP,
                    RetainedOptions.STRONG_ONLY).close();
            assertEquals(DominatorTreeCache.CacheState.HIT,
                    DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());

            DominatorTreeCache.invalidate(file);
            assertFalse(Files.exists(DominatorTreeCache.directoryOf(file)));
            assertEquals(DominatorTreeCache.CacheState.ABSENT,
                    DominatorTreeCache.inspect(file, RetainedOptions.STRONG_ONLY).state());
        }
    }

    private static void patchInt(Path file, long offset, int value) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ByteBuffer buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            buf.putInt(0, value);
            while (buf.hasRemaining()) {
                ch.write(buf, offset + buf.position());
            }
        }
    }
}
