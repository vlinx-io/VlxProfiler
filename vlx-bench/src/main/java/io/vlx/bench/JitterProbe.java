package io.vlx.bench;

import java.util.concurrent.locks.LockSupport;

/**
 * Jitter probe: a dedicated sleeper thread that measures the overshoot between its expected
 * wake-up timestamp and its actual wake-up timestamp.
 *
 * <p>Three of the workloads (CPU, allocation, high thread count) execute single operations in a
 * few nanoseconds, making direct per-op latency measurement impractical. Yet agent-induced pauses
 * matter across every workload: signal interruptions, safepoints, and locks inside JVMTI callbacks
 * can delay application threads. Running this probe thread alongside every workload provides a
 * consistent scheduling-stall metric.
 *
 * <p>Caveat: OS timers (especially on macOS) exhibit tens to hundreds of microseconds of baseline
 * scheduling jitter even without an agent, and more when background processes compete for CPU.
 * These numbers are meaningful only for side-by-side comparison within the same benchmark batch;
 * their absolute values do not represent pure agent pause time.
 */
public final class JitterProbe implements Runnable {

    private static final long PERIOD_NANOS = 1_000_000L;

    private final Histogram histogram = new Histogram();
    private volatile boolean recording;
    private volatile boolean stopped;
    private Thread thread;

    public void start() {
        thread = new Thread(this, "vlx-bench-jitter");
        thread.setDaemon(true);
        thread.start();
    }

    public void beginRecording() {
        histogram.reset();
        recording = true;
    }

    public void endRecording() {
        recording = false;
    }

    public void stop() {
        stopped = true;
        LockSupport.unpark(thread);
    }

    public Histogram histogram() {
        return histogram;
    }

    @Override
    public void run() {
        while (!stopped) {
            long t0 = System.nanoTime();
            LockSupport.parkNanos(PERIOD_NANOS);
            long overshoot = System.nanoTime() - t0 - PERIOD_NANOS;
            if (recording && overshoot > 0) {
                histogram.record(overshoot);
            }
        }
    }
}
