package io.vlinx.profiler.server.live;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link RingBuffer}, focusing on FIFO ordering and exact drop accounting.
 */
class RingBufferTest {

    @Test
    void returnsItemsInInsertionOrderBeforeReachingCapacity() {
        RingBuffer<Integer> buffer = new RingBuffer<>(5);
        for (int i = 1; i <= 3; i++) {
            buffer.add(i);
        }
        assertEquals(3, buffer.size());
        assertEquals(0, buffer.dropped());
        assertArrayEquals(new Integer[]{1, 2, 3}, buffer.toArray(new Integer[0]));
    }

    @Test
    void evictsOldestItemsWhenFull() {
        RingBuffer<Integer> buffer = new RingBuffer<>(3);
        for (int i = 1; i <= 5; i++) {
            buffer.add(i);
        }
        assertEquals(3, buffer.size(), "Size must never exceed capacity");
        assertArrayEquals(new Integer[]{3, 4, 5}, buffer.toArray(new Integer[0]),
                "Most recent items must be retained for live sessions");
        assertEquals(2, buffer.dropped(), "Overwritten items must be counted as dropped");
        assertEquals(5, buffer.accepted(), "Accepted count includes overwritten items");
    }

    @Test
    void clearPreservesCumulativeDropCount() {
        RingBuffer<Integer> buffer = new RingBuffer<>(2);
        for (int i = 1; i <= 5; i++) {
            buffer.add(i);
        }
        assertEquals(3, buffer.dropped());
        buffer.clear();
        assertEquals(0, buffer.size());
        assertEquals(3, buffer.dropped(),
                "Clearing the buffer must not erase cumulative drop accounting");
    }

    @Test
    void reportsFillLevelInPermyriad() {
        RingBuffer<Integer> buffer = new RingBuffer<>(1000);
        assertEquals(0, buffer.fillPermyriad());
        for (int i = 0; i < 250; i++) {
            buffer.add(i);
        }
        assertEquals(2500, buffer.fillPermyriad(), "250/1000 equals 2500 permyriad");
        for (int i = 0; i < 750; i++) {
            buffer.add(i);
        }
        assertEquals(10000, buffer.fillPermyriad(), "Full buffer equals 10000 permyriad");
    }

    @Test
    void rejectsZeroOrNegativeCapacity() {
        assertThrows(IllegalArgumentException.class, () -> new RingBuffer<Integer>(0));
        assertThrows(IllegalArgumentException.class, () -> new RingBuffer<Integer>(-1));
    }

    @Test
    void maintainsExactAccountingUnderConcurrentWrites() throws Exception {
        int writers = 8;
        int perWriter = 5000;
        RingBuffer<Integer> buffer = new RingBuffer<>(100);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(writers);
        for (int w = 0; w < writers; w++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perWriter; i++) {
                        buffer.add(i);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
            t.setDaemon(true);
            t.start();
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "Writer threads did not finish in time");

        long total = (long) writers * perWriter;
        assertEquals(total, buffer.accepted());
        assertEquals(total - buffer.size(), buffer.dropped(),
                "Accepted minus retained size must equal dropped count");
        assertEquals(100, buffer.size());
    }
}
