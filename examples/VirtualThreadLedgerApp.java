import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;

/**
 * Virtual thread accounting target: spawns a fixed number of virtual threads, parks all of them,
 * and waits for a snapshot to be captured.
 *
 * <p>This target turns "how many virtual threads were created" into an exact constant so the count
 * recorded in the snapshot can be verified with zero tolerance. Unlike {@code ThreadZooApp}, which
 * spawns only 25 virtual threads and never hits the registry cap, this target spawns enough virtual
 * threads to exercise both the per-thread registry cap and the overflow aggregation bucket.
 *
 * <p>Because capturing stack traces of unmounted virtual threads requires a JVM safepoint per
 * thread and is too expensive for continuous wall-clock sampling, accurate virtual thread count
 * accounting is the primary guarantee for large parked virtual-thread populations and must remain
 * reliable.
 *
 * <p>Usage: {@code java VirtualThreadLedgerApp <hold-millis>}
 */
public final class VirtualThreadLedgerApp {

    /** Total number of virtual threads to spawn. Read via reflection by verification harnesses. */
    public static final int VIRTUAL_THREADS = 20000;

    /** Call depth before parking so each virtual thread has a non-trivial stack. */
    public static final int STACK_DEPTH = 8;

    /** Name prefix for spawned virtual threads. */
    public static final String NAME_PREFIX = "ledger-vthread-";

    private static volatile boolean stop = false;

    public static void main(String[] args) throws Exception {
        long holdMillis = args.length > 0 ? Long.parseLong(args[0]) : 8000L;
        CountDownLatch ready = new CountDownLatch(VIRTUAL_THREADS);
        List<Thread> all = new ArrayList<>(VIRTUAL_THREADS);
        for (int i = 0; i < VIRTUAL_THREADS; i++) {
            all.add(Thread.ofVirtual().name(NAME_PREFIX + i)
                    .start(() -> descendThenPark(STACK_DEPTH, ready)));
        }
        ready.await();
        System.out.println("Started and parked " + VIRTUAL_THREADS + " virtual threads");
        System.out.flush();
        Thread.sleep(holdMillis);
        stop = true;
        for (Thread t : all) {
            LockSupport.unpark(t);
        }
        System.out.println("Shutting down; tracked " + all.size() + " virtual threads");
    }

    private static void descendThenPark(int depth, CountDownLatch ready) {
        if (depth > 0) {
            descendThenPark(depth - 1, ready);
            return;
        }
        ready.countDown();
        while (!stop) {
            LockSupport.park();
        }
    }
}
