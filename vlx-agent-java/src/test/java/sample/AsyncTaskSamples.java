package sample;

/**
 * Sample {@link Runnable} implementations used by {@code AsyncTaskTransformerTest}.
 *
 * <p>Placed outside {@code io.vlinx.profiler.*} because the transformer skips profiler packages
 * to avoid self-instrumentation; fixtures inside {@code io/vlinx/profiler/} would remain unmodified.
 */
public final class AsyncTaskSamples {

    private AsyncTaskSamples() {
    }

    /** Throws an unchecked exception directly. */
    public static final class ThrowingTask implements Runnable {
        @Override
        public void run() {
            throw new IllegalStateException("task failed");
        }
    }

    /**
     * Throws an unchecked exception through a {@code try-finally} block.
     *
     * <p>{@code javac} emits an explicit {@code ATHROW} inside the protected range for the
     * {@code finally} rethrow; improper exit advice would invoke cleanup twice compared to {@link ThrowingTask}.
     */
    public static final class FinallyTask implements Runnable {
        public static int cleanups;

        @Override
        public void run() {
            try {
                throw new IllegalStateException("task failed");
            } finally {
                cleanups++;
            }
        }
    }

    /** Completes normally. */
    public static final class PlainTask implements Runnable {
        public static int runs;

        @Override
        public void run() {
            runs++;
        }
    }
}
