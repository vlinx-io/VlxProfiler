package io.vlinx.profiler.engine.store;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that disk-backed vectors behave identically to plain in-memory arrays.
 *
 * <p>The key technique here is shrinking the page cache far below the working set size to force
 * continuous page eviction -- dirty pages must be written back and reloaded accurately. Any index
 * arithmetic bug or missed dirty flag in the page cache will cause a mismatch against the reference
 * array, whereas an oversized cache would never trigger eviction at all.
 */
class WorkArraysTest {

    /** 1 MB cache = 16 pages, while the test vectors span dozens of pages to guarantee repeated eviction. */
    private static final String TINY_CACHE = String.valueOf(1L << 20);

    /** Number of ints per 64 KB page. */
    private static final int PAGE_INTS = PageCache.PAGE_BYTES / 4;

    private void withTinyCache(Runnable body) {
        String old = System.getProperty(WorkArrays.PAGE_CACHE_PROPERTY);
        System.setProperty(WorkArrays.PAGE_CACHE_PROPERTY, TINY_CACHE);
        try {
            body.run();
        } finally {
            if (old == null) {
                System.clearProperty(WorkArrays.PAGE_CACHE_PROPERTY);
            } else {
                System.setProperty(WorkArrays.PAGE_CACHE_PROPERTY, old);
            }
        }
    }

    @Test
    void diskBackedIntVectorMatchesHeapArrayUnderFrequentEviction() {
        withTinyCache(() -> {
            int n = 400_000;                  // 1.6 MB working set with a 1 MB cache
            int[] expected = new int[n];
            try (WorkArrays arrays = WorkArrays.open(0, StorageMode.DISK)) {
                assertTrue(arrays.spilling());
                IntVector v = arrays.ints("t", n, AccessHint.RANDOM);
                Random random = new Random(20260818L);
                for (int round = 0; round < 200_000; round++) {
                    int i = random.nextInt(n);
                    int value = random.nextInt();
                    expected[i] = value;
                    v.set(i, value);
                }
                for (int round = 0; round < 50_000; round++) {
                    int i = random.nextInt(n);
                    expected[i]++;
                    v.increment(i);
                }
                for (int i = 0; i < n; i++) {
                    assertEquals(expected[i], v.get(i), "index " + i);
                }
            }
        });
    }

    @Test
    void diskBackedLongVectorMatchesHeapArrayUnderFrequentEviction() {
        withTinyCache(() -> {
            int n = 300_000;                  // 2.4 MB
            long[] expected = new long[n];
            try (WorkArrays arrays = WorkArrays.open(0, StorageMode.DISK)) {
                LongVector v = arrays.longs("t", n, AccessHint.RANDOM);
                Random random = new Random(7L);
                for (int round = 0; round < 200_000; round++) {
                    int i = random.nextInt(n);
                    long delta = random.nextLong();
                    expected[i] += delta;
                    v.add(i, delta);
                }
                for (int i = 0; i < n; i++) {
                    assertEquals(expected[i], v.get(i), "index " + i);
                }
            }
        });
    }

    @Test
    void fillSetsEveryElementToTargetValue() {
        withTinyCache(() -> {
            int n = 200_000;
            try (WorkArrays arrays = WorkArrays.open(0, StorageMode.DISK)) {
                IntVector v = arrays.ints("t", n, AccessHint.SEQUENTIAL);
                // Dirty pages across the vector first; bulk fill must overwrite previously materialized content.
                for (int i = 0; i < n; i += 7) {
                    v.set(i, i);
                }
                v.fill(-2);
                for (int i = 0; i < n; i++) {
                    assertEquals(-2, v.get(i), "index " + i);
                }
                v.fill(0);
                for (int i = 0; i < n; i++) {
                    assertEquals(0, v.get(i), "index " + i);
                }
            }
        });
    }

    @Test
    void sequentialHintDoesNotEvictRandomlyAccessedHotPages() {
        withTinyCache(() -> {
            try (WorkArrays arrays = WorkArrays.open(0, StorageMode.DISK)) {
                // 16-page cache: 'hot' occupies 8 randomly read pages; 'stream' writes sequentially across 800 pages.
                IntVector hot = arrays.ints("hot", 8L * PAGE_INTS, AccessHint.RANDOM);
                for (long i = 0; i < hot.length(); i++) {
                    hot.set(i, (int) i);
                }
                IntVector stream = arrays.ints("stream", 800L * PAGE_INTS, AccessHint.SEQUENTIAL);
                long before = arrays.pageMissCount();
                for (long i = 0; i < stream.length(); i++) {
                    stream.set(i, 1);
                    // Touch 'hot' only once every 40 scanned pages -- an interval far exceeding total cache slots,
                    // which would have evicted 'hot' under a plain undifferentiated LRU policy.
                    if (i % (40L * PAGE_INTS) == 0) {
                        for (long j = 0; j < hot.length(); j += PAGE_INTS) {
                            assertEquals((int) j, hot.get(j));
                        }
                    }
                }
                long misses = arrays.pageMissCount() - before;
                // The sequential scan incurs 800 misses and the 8 hot pages should miss at most once.
                // If sequential and random pages competed in a single pool, re-reading 8 pages across 20 rounds would add >100 misses.
                assertTrue(misses < 880, "page misses=" + misses + "; sequential scan evicted random hot pages");
            }
        });
    }

    @Test
    void heapModeDoesNotCreateTemporaryFiles() {
        try (WorkArrays arrays = WorkArrays.open(1000, StorageMode.HEAP)) {
            assertFalse(arrays.spilling());
            IntVector v = arrays.ints("t", 100, AccessHint.RANDOM);
            v.fill(9);
            assertEquals(9, v.get(99));
            assertEquals(0, arrays.pageCacheCapacityBytes());
        }
    }

    @Test
    void autoModeSwitchesStorageByObjectCount() {
        try (WorkArrays small = WorkArrays.open(1_000_000, StorageMode.AUTO)) {
            assertFalse(small.spilling(), "1M objects should stay on heap");
        }
        try (WorkArrays big = WorkArrays.open(WorkArrays.DEFAULT_SPILL_THRESHOLD + 1,
                StorageMode.AUTO)) {
            assertTrue(big.spilling(), "object count above threshold must spill to disk");
        }
    }

}
