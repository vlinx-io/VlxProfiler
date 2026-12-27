package io.vlx.bench;

import java.util.concurrent.CyclicBarrier;

/**
 * High-thread-count workload: hundreds of threads concurrently run the same integer loop to
 * measure how agent overhead scales with thread count.
 *
 * <p>Why this has its own category: a signal-based sampler delivers a signal across active Java
 * threads each sampling interval, scaling linearly with thread count; a JVMTI sampler using
 * {@code GetAllStackTraces} must bring every thread to a safepoint. The single-threaded CPU
 * workload cannot expose that scaling cost.
 *
 * <p>Worker threads are created once in {@link #setup} and reused across rounds via barriers so
 * measurement captures steady-state execution rather than thread creation overhead.
 */
public final class ThreadsWorkload implements Workload {

    private int threadCount;
    private Thread[] threads;
    private CyclicBarrier startBarrier;
    private CyclicBarrier endBarrier;
    private volatile long opsThisRound;
    private volatile boolean stop;
    private long[] checksums;

    @Override
    public String name() {
        return "threads";
    }

    @Override
    public void setup(Options options) throws Exception {
        threadCount = options.intVal("thread-count", 256);
        threads = new Thread[threadCount];
        checksums = new long[threadCount];
        startBarrier = new CyclicBarrier(threadCount + 1);
        endBarrier = new CyclicBarrier(threadCount + 1);

        for (int t = 0; t < threadCount; t++) {
            final int id = t;
            Thread thread = new Thread(() -> workerLoop(id), "bench-worker-" + t);
            thread.setDaemon(true);
            threads[t] = thread;
            thread.start();
        }
    }

    private void workerLoop(int id) {
        try {
            long h = 0x2545F4914F6CDD1DL + id;
            while (true) {
                startBarrier.await();
                if (stop) return;
                long myOps = opsThisRound / threadCount;
                for (long i = 0; i < myOps; i++) {
                    h ^= h << 13;
                    h ^= h >>> 7;
                    h ^= h << 17;
                    h = h * 0x9E3779B97F4A7C15L + 0x0123456789ABCDEFL;
                }
                checksums[id] = h;
                endBarrier.await();
            }
        } catch (Exception e) {
            // Barrier throws during teardown; exit cleanly.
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
        return null;
    }

    @Override
    public long bytesPerOp() {
        return 0;
    }

    @Override
    public String description() {
        return "N platform threads (default 256) running integer-mixing loops in parallel; threads created once in setup and reused";
    }
}
