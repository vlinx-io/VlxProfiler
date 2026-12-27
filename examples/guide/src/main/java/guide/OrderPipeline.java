package guide;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Scenario {@code starvation}: order submission pipeline.
 *
 * <p><b>Planted defect</b>: {@link #submit} submits an outer order-processing task to a fixed
 * 2-thread pool, and that task submits two child tasks (stock check and shipping calculation) to
 * the <b>same pool</b> and blocks waiting for their results. Under concurrency, both pool threads
 * block waiting on queued child tasks while no worker thread is free to run them, causing 2-second
 * timeouts (thread-pool starvation).
 *
 * <p><b>Expected finding</b>: in Thread Dumps, almost all {@code order-pool} threads are parked in
 * {@code FutureTask.get}; {@code vlx diagnose} reports thread-pool starvation.
 *
 * <p><b>Proper fix</b>: execute child tasks on a separate pool, or compose them asynchronously with
 * {@code CompletableFuture} without blocking pool threads.
 */
final class OrderPipeline {

    private static final AtomicLong THREAD_SEQ = new AtomicLong();

    private static final ExecutorService POOL = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "order-pool-" + THREAD_SEQ.incrementAndGet());
        t.setDaemon(true);
        return t;
    });

    static final AtomicLong TIMEOUTS = new AtomicLong();

    private OrderPipeline() {
    }

    static boolean submit(int orderId) throws InterruptedException {
        Future<Boolean> order = POOL.submit(() -> process(orderId));
        try {
            return order.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            TIMEOUTS.incrementAndGet();
            order.cancel(true);
            return false;
        }
    }

    private static boolean process(int orderId) throws InterruptedException {
        Future<Boolean> stock = POOL.submit(() -> {
            Waits.sleep(20);
            return true;
        });
        Future<Integer> shipping = POOL.submit(() -> {
            Waits.sleep(20);
            return orderId % 30;
        });
        try {
            return stock.get(2, TimeUnit.SECONDS) && shipping.get(2, TimeUnit.SECONDS) >= 0;
        } catch (ExecutionException | TimeoutException e) {
            TIMEOUTS.incrementAndGet();
            return false;
        }
    }
}
