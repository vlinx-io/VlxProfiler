package io.vlinx.profiler.agent.trigger;

/**
 * Runtime entry point for method-invocation triggers. Every instrumented target method calls
 * {@link #onCall} on method entry.
 *
 * <p>Unlike full CPU instrumentation mode -- which instruments thousands of methods and budgets
 * overhead at the nanosecond level -- method triggers target a handful of explicitly selected
 * methods and invoke heavyweight trigger actions such as saving snapshots or capturing heap dumps.
 * The primary runtime invariant here is complete fault isolation from the profiled application.
 */
public final class MethodTriggerRuntime {

    /** JVM internal name referenced directly by emitted bytecode. */
    public static final String INTERNAL_NAME =
            "io/vlinx/profiler/agent/trigger/MethodTriggerRuntime";
    public static final String ON_CALL_DESC = "(ILjava/lang/String;[Ljava/lang/Object;)V";

    /** Maximum number of characters printed for a String argument before truncating with an ellipsis. */
    private static final int MAX_STRING = 64;

    /**
     * Per-thread reentrancy guard.
     *
     * <p>Trigger actions such as saving a snapshot may upcall into Java (for example, reading system
     * properties). If a watched method lies on that path, re-entering {@link #onCall} on the same
     * thread would recurse infinitely; this flag drops nested trigger invocations on the active thread.
     */
    private static final ThreadLocal<boolean[]> IN_TRIGGER =
            ThreadLocal.withInitial(() -> new boolean[1]);

    private MethodTriggerRuntime() {
    }

    /**
     * Invoked on entry to a watched method.
     *
     * @param index  native method-trigger index
     * @param method precomputed {@code ClassName.methodName} label baked in at instrumentation time
     * @param args   boxed method arguments, or {@code null} when argument capture is disabled
     */
    public static void onCall(int index, String method, Object[] args) {
        boolean[] guard = IN_TRIGGER.get();
        if (guard[0]) {
            return;
        }
        guard[0] = true;
        try {
            MethodTriggerNative.fire(index, describe(method, args, index));
        } catch (Throwable t) {
            // Never allow trigger evaluation or argument formatting failures to affect the profiled application.
        } finally {
            guard[0] = false;
        }
    }

    /**
     * Formats the method name, optional arguments, and current thread name.
     *
     * <p>Argument formatting follows two safety rules:
     *
     * <p>First, <b>never invoke {@code toString()} on arbitrary user objects</b>. Application
     * {@code toString()} implementations may throw, run slowly, or trigger side effects such as
     * lazy collection loading or network I/O. Reference types other than boxed primitives and
     * {@link String} are formatted using their simple class name only.
     *
     * <p>Second, <b>redact {@link String} contents by default, printing only length</b>. String
     * arguments often carry sensitive user data (SQL queries, phone numbers, tokens). Full string
     * values are printed only when explicitly opted into via {@code printMethodCall(values)}.
     */
    private static String describe(String method, Object[] args, int index) {
        StringBuilder sb = new StringBuilder(96);
        sb.append(method);
        if (args != null) {
            boolean values = MethodTriggerNative.wantsArgValues(index);
            sb.append('(');
            for (int i = 0; i < args.length; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                appendArg(sb, args[i], values);
            }
            sb.append(')');
        }
        sb.append("  thread ").append(Thread.currentThread().getName());
        return sb.toString();
    }

    private static void appendArg(StringBuilder sb, Object arg, boolean values) {
        if (arg == null) {
            sb.append("null");
            return;
        }
        // Boxed primitives use side-effect-free JDK toString() implementations.
        if (arg instanceof Number || arg instanceof Boolean || arg instanceof Character) {
            sb.append(arg);
            return;
        }
        if (arg instanceof String) {
            String text = (String) arg;
            if (!values) {
                sb.append("String(length ").append(text.length()).append(')');
                return;
            }
            sb.append('"');
            if (text.length() > MAX_STRING) {
                sb.append(text, 0, MAX_STRING).append("...");
            } else {
                sb.append(text);
            }
            sb.append('"');
            return;
        }
        // Format arbitrary user objects by simple class name only; never call user toString().
        sb.append(arg.getClass().getSimpleName());
    }
}
