package io.vlx.bench;

import java.util.concurrent.CyclicBarrier;

/**
 * Lock-contention workload: multiple threads contend for a single intrinsic lock, doing brief
 * arithmetic inside the critical section.
 *
 * <p>Equal-sized work loops run both inside and outside the critical section. Both are essential:
 * without work outside the lock, the thread releasing the monitor immediately re-acquires it
 * (intrinsic {@code synchronized} handoff is unfair) while other threads are still parked,
 * causing almost every acquisition to take the uncontended fast path. That yields a measured p50
 * wait time of 0 and rarely triggers JVMTI {@code MonitorContendedEnter}, failing to exercise
 * {@code locks=true}. Adding matching work outside keeps the monitor saturated with a real wait
 * queue.
 *
 * <p>This workload specifically targets the agent's {@code locks=true} mode, which enables JVMTI
 * {@code MonitorContendedEnter} and {@code MonitorContendedEntered} events. Every contended
 * acquisition fires two callbacks and unwinds the stack inside the callback. Uncontended locks
 * (thin/lightweight path) do not fire these events, so genuine contention is required to measure
 * the true overhead.
 */
public final class LockWorkload implements Workload {

    private final Object lock = new Object();
    private long shared;

    private int threadCount;
    private int insideRounds;
    private int outsideRounds;
    private Thread[] threads;
    private CyclicBarrier startBarrier;
    private CyclicBarrier endBarrier;
    private volatile long opsThisRound;
    private volatile boolean stop;
    private Histogram[] perThread;
    private final Histogram merged = new Histogram();
    private long[] checksums;

    @Override
    public String name() {
        return "lock";
    }

    @Override
    public void setup(Options options) throws Exception {
        threadCount = options.intVal("lock-threads", Runtime.getRuntime().availableProcessors());
        insideRounds = options.intVal("lock-inside-rounds", 200);
        outsideRounds = options.intVal("lock-outside-rounds", 200);
        threads = new Thread[threadCount];
        perThread = new Histogram[threadCount];
        checksums = new long[threadCount];
        // Include the driver thread in the barriers so it coordinates round start and completion.
        startBarrier = new CyclicBarrier(threadCount + 1);
        endBarrier = new CyclicBarrier(threadCount + 1);

        for (int t = 0; t < threadCount; t++) {
            final int id = t;
            perThread[t] = new Histogram();
            Thread thread = new Thread(() -> workerLoop(id), "lock-contender-" + t);
            thread.setDaemon(true);
            threads[t] = thread;
            thread.start();
        }
    }

    private void workerLoop(int id) {
        try {
            while (true) {
                startBarrier.await();
                if (stop) return;
                long myOps = opsThisRound / threadCount;
                Histogram h = perThread[id];
                long localSum = 0;
                long outside = id + 1;
                final int inRounds = insideRounds;
                final int outRounds = outsideRounds;
                for (long i = 0; i < myOps; i++) {
                    long t0 = System.nanoTime();
                    synchronized (lock) {
                        long t1 = System.nanoTime();
                        h.record(t1 - t0);
                        long x = shared;
                        for (int k = 0; k < inRounds; k++) {
                            x = x * 6364136223846793005L + 1442695040888963407L;
                        }
                        shared = x;
                        localSum += x;
                    }
                    // Work outside the critical section is mandatory (see class Javadoc): without giving other
                    // threads a window to acquire the monitor, real contention never develops.
                    for (int k = 0; k < outRounds; k++) {
                        outside = outside * 6364136223846793005L + 1442695040888963407L;
                    }
                    localSum += outside & 1;
                }
                checksums[id] = localSum;
                endBarrier.await();
            }
        } catch (Exception e) {
            // Barrier throws when workers are stopped during teardown; exit cleanly.
        }
    }

    @Override
    public long run(long ops) throws Exception {
        opsThisRound = ops;
        startBarrier.await();
        endBarrier.await();
        long sum = 0;
        for (long c : checksums) sum += c;
        return sum;
    }

    @Override
    public void teardown() throws Exception {
        stop = true;
        startBarrier.await();
        for (Thread t : threads) t.join(2000);
    }

    @Override
    public Histogram opLatency() {
        merged.reset();
        for (Histogram h : perThread) merged.add(h);
        return merged;
    }

    /** Clears per-thread histograms after warmup; the merged histogram is recomputed on demand. */
    @Override
    public void resetLatency() {
        for (Histogram h : perThread) h.reset();
    }

    @Override
    public long bytesPerOp() {
        return 0;
    }

    @Override
    public String description() {
        return "N threads contending on one synchronized lock, " + insideRounds
                + " LCG rounds inside critical section and " + outsideRounds + " outside; "
                + "one op = one critical-section entry, latency measures lock acquisition wait time";
    }
}
