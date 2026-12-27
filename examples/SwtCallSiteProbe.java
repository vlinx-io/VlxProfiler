/**
 * Bytecode-only verification of SWT call-site rewriting without launching a GUI display.
 *
 * <h2>Why not instantiate a live Display here</h2>
 *
 * <p>Calling SWT's {@code Display.asyncExec} / {@code syncExec} requires an active
 * {@code Display}. On macOS, constructing a {@code Display} requires {@code -XstartOnFirstThread}
 * and a window-server connection, which spawns a Dock icon and can steal keyboard focus during
 * headless test runs. See {@link SwtTraceDemo} for the full event-loop test.
 *
 * <h2>What this class verifies</h2>
 *
 * <p>Call-site rewriting inspects only the bytecode invoke instruction's receiver type, method
 * name, and descriptor without needing a live {@code Display} instance. Compiled against the real
 * SWT jar, this class loads without executing {@link #neverCalled}, confirming that the
 * instrumentation call-site table recognizes the exact signatures of both SWT submission methods.
 */
public class SwtCallSiteProbe {

    public static void main(String[] args) {
        System.out.println("SWT call sites loaded without executing them");
    }

    /**
     * Never invoked; exists solely to emit the two bytecode call sites for instrumentation
     * verification.
     */
    static void neverCalled(org.eclipse.swt.widgets.Display display, Runnable task) {
        display.asyncExec(task);
        display.syncExec(task);
    }
}
