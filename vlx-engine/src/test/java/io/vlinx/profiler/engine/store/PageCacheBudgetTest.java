package io.vlinx.profiler.engine.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link PageCacheBudget} max-min fair allocation, idle parking, hard pool limits, and
 * bit-for-bit data integrity of {@link PagedIntVector} under continuous concurrent resize churn.
 */
class PageCacheBudgetTest {

    /** 64 MB = four 16 MB blocks. */
    private static final String BUDGET = String.valueOf(64L << 20);

    private static final long BLOCK = 16L << 20;

    private String oldBudget;
    private String oldExplicit;

    @BeforeEach
    void setUpSmallBudget() {
        oldBudget = System.getProperty(WorkArrays.PAGE_CACHE_BUDGET_PROPERTY);
        // Clear explicit per-cache size override so WorkArrays uses PageCacheBudget allocation.
        oldExplicit = System.getProperty(WorkArrays.PAGE_CACHE_PROPERTY);
        System.clearProperty(WorkArrays.PAGE_CACHE_PROPERTY);
        System.setProperty(WorkArrays.PAGE_CACHE_BUDGET_PROPERTY, BUDGET);
        PageCacheBudget.resetForTesting();
    }

    @AfterEach
    void restoreBudgetProperties() {
        restore(WorkArrays.PAGE_CACHE_BUDGET_PROPERTY, oldBudget);
        restore(WorkArrays.PAGE_CACHE_PROPERTY, oldExplicit);
        PageCacheBudget.resetForTesting();
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    void singleActiveLeaseReceivesEntireBudget() {
        PageCacheBudget budget = PageCacheBudget.instance();
        assertEquals(4 * BLOCK, budget.totalBytes());
        PageCacheBudget.Lease only = budget.acquire("only");
        assertEquals(4 * BLOCK, only.targetBytes());
        only.close();
        assertEquals(0, budget.leaseCount());
    }

    @Test
    void fourConcurrentLeasesReceiveOneBlockEach() {
        PageCacheBudget budget = PageCacheBudget.instance();
        PageCacheBudget.Lease[] leases = new PageCacheBudget.Lease[4];
        for (int i = 0; i < leases.length; i++) {
            leases[i] = budget.acquire("l" + i);
        }
        long sum = 0;
        for (PageCacheBudget.Lease lease : leases) {
            assertEquals(BLOCK, lease.targetBytes(), "Each lease should receive exactly 1 block");
            sum += lease.targetBytes();
        }
        assertEquals(budget.totalBytes(), sum, "Sum of target quotas must equal total budget");
        for (PageCacheBudget.Lease lease : leases) {
            lease.close();
        }
    }

    @Test
    void closingLeaseImmediatelyRedistributesQuotaToRemainingLeases() {
        PageCacheBudget budget = PageCacheBudget.instance();
        PageCacheBudget.Lease a = budget.acquire("a");
        PageCacheBudget.Lease b = budget.acquire("b");
        assertEquals(2 * BLOCK, a.targetBytes());
        b.close();
        assertEquals(4 * BLOCK, a.targetBytes(), "Remaining lease should receive full budget after peer closes");
        a.close();
    }

    @Test
    void parkedLeaseYieldsSurplusQuotaToActiveLease() {
        PageCacheBudget budget = PageCacheBudget.instance();
        PageCacheBudget.Lease idle = budget.acquire("idle");
        PageCacheBudget.Lease busy = budget.acquire("busy");
        assertEquals(2 * BLOCK, busy.targetBytes());

        idle.park();
        assertEquals(BLOCK, idle.targetBytes(), "Parked lease retains minimum 1 block");
        assertEquals(3 * BLOCK, busy.targetBytes(), "Active lease receives freed blocks");

        idle.unpark();
        assertEquals(2 * BLOCK, busy.targetBytes(), "Unparking restores equal split");
        idle.close();
        busy.close();
    }

    @Test
    void checkedOutBlocksNeverExceedTotalBudgetPool() {
        PageCacheBudget budget = PageCacheBudget.instance();
        // Acquire more leases than total blocks; the pool must still strictly cap direct allocations.
        PageCacheBudget.Lease[] leases = new PageCacheBudget.Lease[8];
        for (int i = 0; i < leases.length; i++) {
            leases[i] = budget.acquire("l" + i);
        }
        long taken = 0;
        java.util.List<java.nio.ByteBuffer> blocks = new java.util.ArrayList<>();
        for (int i = 0; i < 100; i++) {
            java.nio.ByteBuffer block = budget.takeBlock();
            if (block == null) {
                break;
            }
            blocks.add(block);
            taken += PageCache.BLOCK_BYTES;
        }
        assertEquals(budget.totalBytes(), taken, "Pool must never hand out more bytes than total budget");
        assertNull(budget.takeBlock(), "Exhausted pool must return null");
        for (java.nio.ByteBuffer block : blocks) {
            budget.returnBlock(block);
        }
        for (PageCacheBudget.Lease lease : leases) {
            lease.close();
        }
    }

    @Test
    void pagedVectorRemainsBitIdenticalToReferenceArrayUnderConcurrentBudgetChurn() throws Exception {
        int n = 8_000_000;                 // 32 MB, twice the 16 MB minimum shrink target
        int[] expected = new int[n];
        AtomicReference<Throwable> failure = new AtomicReference<>();
        // Churn peer leases on a background thread while the main thread performs random writes and
        // increments, forcing repeated shrink/evict/compact/grow cycles.
        CountDownLatch stop = new CountDownLatch(1);
        Thread churn = new Thread(() -> {
            PageCacheBudget budget = PageCacheBudget.instance();
            try {
                while (stop.getCount() > 0) {
                    PageCacheBudget.Lease l1 = budget.acquire("churn1");
                    PageCacheBudget.Lease l2 = budget.acquire("churn2");
                    PageCacheBudget.Lease l3 = budget.acquire("churn3");
                    Thread.sleep(1);
                    l1.close();
                    l2.close();
                    l3.close();
                    Thread.sleep(1);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "budget-churn");
        churn.setDaemon(true);
        churn.start();

        try (WorkArrays arrays = WorkArrays.open(0, StorageMode.DISK)) {
            assertTrue(arrays.spilling());
            IntVector v = arrays.ints("t", n, AccessHint.RANDOM);
            Random random = new Random(20260826L);
            for (int round = 0; round < 300_000; round++) {
                int i = random.nextInt(n);
                int value = random.nextInt();
                expected[i] = value;
                v.set(i, value);
            }
            for (int round = 0; round < 100_000; round++) {
                int i = random.nextInt(n);
                expected[i]++;
                v.increment(i);
            }
            for (int i = 0; i < n; i++) {
                assertEquals(expected[i], v.get(i), "Mismatch at index " + i);
            }
        } finally {
            stop.countDown();
            churn.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertNull(failure.get(), "Background budget-churn thread failed");
    }
}
