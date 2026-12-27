package sample;

/**
 * Target fixture for CPU instrumentation transformer tests.
 *
 * <p>Must reside outside {@code io.vlinx.profiler.*} because the instrumentation guard skips
 * profiler-owned classes by package prefix.
 *
 * <p>Covers four distinct bytecode shapes -- plain method, constructor, uncaught exception throw,
 * and locally caught exception -- each exercising different entry/exit instrumentation edge cases.
 */
public class InstrumentSample {

    private final int base;

    public InstrumentSample(int base) {
        this.base = base;
    }

    public int plain(int x) {
        return base + x;
    }

    public int callsOther(int x) {
        return plain(x) + plain(x + 1);
    }

    public int throwsUp() {
        throw new IllegalStateException("intentional");
    }

    public int catchesItself() {
        try {
            return throwsUp();
        } catch (IllegalStateException e) {
            return -1;
        }
    }
}
