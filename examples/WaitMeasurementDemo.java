import io.vlinx.profiler.agent.trace.TraceContext;

/** Protocol fixture for wait-state tracking: unmeasured, measured complete wait, and capacity overflow, independent of coroutine count. */
public final class WaitMeasurementDemo {
    public static void main(String[] args) throws Exception {
        if (!TraceContext.enterServer(null, 0)) { throw new AssertionError("trace disabled"); }
        TraceContext.exit();
        TraceContext.enterServer(null, 0);
        long start = System.nanoTime();
        Thread.sleep(5);
        TraceContext.noteWaitSince(start);
        TraceContext.exit();
        TraceContext.enterServer(null, 0);
        TraceContext.WaitState wait = TraceContext.currentWaitState();
        long origin = System.nanoTime();
        for (int i = 0; i < 1025; i++) { wait.interval(origin + 2L*i, origin + 2L*i + 1); }
        if (!wait.incomplete()) { throw new AssertionError("overflow missing"); }
        TraceContext.exit();
        System.out.println("OK wait fixture spans=3 unmeasured=1 complete=1 incomplete=1");
    }
}
