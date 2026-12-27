import org.eclipse.swt.widgets.Display;
import io.vlinx.profiler.agent.trace.TraceContext;
import io.vlinx.profiler.agent.probe.ProbeRuntime;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Real SWT Display event loop; requires {@code -XstartOnFirstThread} on macOS. */
public final class SwtTraceDemo {
    public static final int REQUESTS = 8;
    public static final int SHAPES = 2;
    public static final int TOTAL_TASKS = REQUESTS * SHAPES;
    public static void main(String[] args) throws Exception {
        Display display = new Display();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread driver = new Thread(() -> {
            try {
                SwtRequests requests = new SwtRequests(display);
                for (int i = 0; i < REQUESTS; i++) { requests.handle("req-" + i); }
            } catch (Throwable t) { error.set(t); }
            finally { display.asyncExec(() -> { }); }
        }, "swt-request-driver");
        driver.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try {
            while (driver.isAlive()) {
                if (System.nanoTime() > deadline) { throw new AssertionError("SWT event loop timeout"); }
                if (!display.readAndDispatch()) { Thread.sleep(1); }
            }
            driver.join(1000);
            if (error.get() != null) { throw new AssertionError("SWT request failed", error.get()); }
            if (ProbeRuntime.captureSplit() != 0 || TraceContext.depth() != 0) {
                throw new AssertionError("Display thread retained request context");
            }
            System.out.println("SWT tasks=" + TOTAL_TASKS + " displayThread=" + Thread.currentThread().getName());
        } finally { display.dispose(); }
    }
}
class SwtRequests {
    private final Display display;
    SwtRequests(Display display) { this.display = display; }
    public void handle(String tag) throws Exception {
        boolean pushed = TraceContext.enterServer(null, 0);
        long parent = TraceContext.currentSpanId();
        try {
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            display.asyncExec(() -> {
                try { SwtSteps.work("s0@" + tag, parent); }
                catch (Throwable t) { error.set(t); }
                finally { done.countDown(); }
            });
            if (!done.await(10, TimeUnit.SECONDS)) { throw new AssertionError("asyncExec timeout"); }
            if (error.get() != null) { throw new AssertionError(error.get()); }
            display.syncExec(() -> SwtSteps.work("s1@" + tag, parent));
        } finally { if (pushed) { TraceContext.exit(); } }
    }
}
class SwtSteps {
    public static void work(String label, long parent) {
        if (TraceContext.currentSpanId() != parent) { throw new AssertionError("SWT parent mismatch: " + label); }
        if (!TraceContext.enterClient(0)) { throw new AssertionError("client span missing"); }
        TraceContext.exit();
    }
}
