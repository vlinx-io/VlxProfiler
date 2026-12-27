package io.vlinx.profiler.agent.probe;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Hardcoded method-level whitelist of bootstrap-loaded JDK methods eligible for probe
 * instrumentation. This table cannot be extended via configuration or user definitions.
 *
 * <h2>Why Method-Level Pinning Is Mandatory</h2>
 *
 * <p>Instrumenting methods invoked by the probe reentrancy guard or runtime itself (such as
 * {@code ThreadLocal.get} or {@code AtomicLong.incrementAndGet}) causes infinite recursion as soon
 * as the guard attempts to record a dropped reentrant call, hanging the JVM at 100% CPU without
 * logging an error. Allowing entire JDK classes is insufficient because even safe classes like
 * {@code java.io.FileInputStream} have only specific syscall-issuing methods that should be
 * intercepted.
 *
 * <h2>Explicit Deny List</h2>
 *
 * <p>{@link #NEVER} enumerates class prefixes used by the bootstrap bridge and agent runtime
 * infrastructure. At class initialization time, {@link #checkAgainstNever} verifies that no
 * whitelisted entry collides with {@link #NEVER}, failing immediately during tests/build rather
 * than at target runtime.
 */
public final class BootstrapWhitelist {

    /**
     * Class prefixes that must never appear in the bootstrap whitelist under any circumstances.
     */
    private static final String[] NEVER = {
            "java/lang/ThreadLocal",
            "java/util/concurrent/",
            "java/lang/Thread",
            "java/lang/String",
            "java/lang/StringBuilder",
            "java/lang/System",
            "java/lang/Class",
            "java/lang/ClassLoader",
            "java/lang/Object",
            "java/lang/invoke/",
            "java/lang/ref/",
            "java/util/Arrays",
            "java/util/HashMap",
            "java/util/AbstractList",
            "jdk/internal/",
            "io/vlinx/profiler/",
    };

    /**
     * Allowed methods formatted as {@code internalClassName#methodName} or
     * {@code internalClassName#methodName#descriptor}.
     *
     * <p>Entries omitting the descriptor match across minor signature variations across JDK
     * releases (such as boolean flag parameters on {@code FileChannelImpl.open}).
     */
    private static final Set<String> ALLOWED = build();

    /** Distinct internal class names covered by {@link #ALLOWED} for fast class-level filtering. */
    private static final Set<String> ALLOWED_CLASSES = classesOf(ALLOWED);

    private BootstrapWhitelist() {
    }

    private static Set<String> build() {
        Set<String> allowed = new LinkedHashSet<>();

        // ---- File I/O ----
        // open attaches the file path to the stream receiver without emitting an event.
        allowed.add("java/io/FileInputStream#open#(Ljava/lang/String;)V");
        allowed.add("java/io/FileInputStream#read#([BII)I");
        allowed.add("java/io/FileInputStream#read#()I");
        allowed.add("java/io/FileOutputStream#open#(Ljava/lang/String;Z)V");
        allowed.add("java/io/FileOutputStream#write#([BII)V");
        allowed.add("java/io/FileOutputStream#write#(I)V");
        // NIO FileChannel covers modern file I/O paths that bypass FileInputStream/FileOutputStream.
        allowed.add("sun/nio/ch/FileChannelImpl#open");
        allowed.add("sun/nio/ch/FileChannelImpl#read");
        allowed.add("sun/nio/ch/FileChannelImpl#write");

        // ---- Socket I/O ----
        // connect attaches the remote address to the socket/channel receiver without emitting an event.
        allowed.add("sun/nio/ch/SocketChannelImpl#connect#(Ljava/net/SocketAddress;)Z");
        allowed.add("sun/nio/ch/SocketChannelImpl#read#(Ljava/nio/ByteBuffer;)I");
        allowed.add("sun/nio/ch/SocketChannelImpl#write#(Ljava/nio/ByteBuffer;)I");
        allowed.add("sun/nio/ch/NioSocketImpl#connect#(Ljava/net/SocketAddress;I)V");
        allowed.add("sun/nio/ch/NioSocketImpl#read#([BII)I");
        allowed.add("sun/nio/ch/NioSocketImpl#write#([BII)V");

        // ---- Subprocesses ----
        allowed.add("java/lang/ProcessBuilder#start#()Ljava/lang/Process;");

        // ---- JNDI ----
        // Only String overloads are allowed; javax.naming.Name overloads would invoke arbitrary toString().
        allowed.add("javax/naming/InitialContext#lookup#(Ljava/lang/String;)Ljava/lang/Object;");
        allowed.add("javax/naming/InitialContext#bind#(Ljava/lang/String;Ljava/lang/Object;)V");
        allowed.add("javax/naming/InitialContext#rebind#(Ljava/lang/String;Ljava/lang/Object;)V");

        // ---- RMI ----
        // Only the reflective Method overload is allowed so legacy RemoteCall stubs are not double-counted.
        allowed.add("sun/rmi/server/UnicastRef#invoke"
                + "#(Ljava/rmi/Remote;Ljava/lang/reflect/Method;[Ljava/lang/Object;J)"
                + "Ljava/lang/Object;");

        checkAgainstNever(allowed);
        return Collections.unmodifiableSet(allowed);
    }

    /**
     * Asserts at class initialization time that {@code allowed} is disjoint from {@link #NEVER}.
     */
    private static void checkAgainstNever(Set<String> allowed) {
        for (String entry : allowed) {
            String className = entry.substring(0, entry.indexOf('#'));
            for (String never : NEVER) {
                if (className.startsWith(never)) {
                    throw new IllegalStateException("Bootstrap whitelist contains forbidden class: "
                            + className + " (matches deny prefix " + never + "). "
                            + "Instrumenting this class risks infinite recursion in the probe runtime");
                }
            }
        }
    }

    private static Set<String> classesOf(Set<String> allowed) {
        Set<String> classes = new LinkedHashSet<>();
        for (String entry : allowed) {
            classes.add(entry.substring(0, entry.indexOf('#')));
        }
        return Collections.unmodifiableSet(classes);
    }

    /** Returns {@code true} if {@code internalClassName} (slash-separated) has any whitelisted methods. */
    public static boolean coversClass(String internalClassName) {
        return internalClassName != null && ALLOWED_CLASSES.contains(internalClassName);
    }

    /** Returns {@code true} if the specified method is permitted on the bootstrap whitelist. */
    public static boolean allows(String internalClassName, String methodName,
                                 String descriptor) {
        if (internalClassName == null || methodName == null) {
            return false;
        }
        String withoutDescriptor = internalClassName + "#" + methodName;
        return ALLOWED.contains(withoutDescriptor)
                || ALLOWED.contains(withoutDescriptor + "#" + descriptor);
    }

    /** Returns the total number of entries in the bootstrap whitelist. */
    public static int size() {
        return ALLOWED.size();
    }

    /**
     * Returns the number of whitelist entries belonging to {@code internalClassNames}, used to
     * validate instrumented method counts when only a subset of bootstrap probes are enabled.
     */
    public static int sizeFor(Set<String> internalClassNames) {
        int count = 0;
        for (String entry : ALLOWED) {
            if (internalClassNames.contains(entry.substring(0, entry.indexOf('#')))) {
                count++;
            }
        }
        return count;
    }

    /** Returns all internal class names covered by the whitelist in insertion order. */
    public static Set<String> coveredClasses() {
        return ALLOWED_CLASSES;
    }

    /** Returns a defensive copy of the deny-list prefixes for unit tests. */
    public static String[] neverList() {
        return NEVER.clone();
    }
}
