package io.vlinx.profiler.agent.probe;

/**
 * Safety guardrails for probe bytecode instrumentation.
 *
 * <p>Most built-in probes target narrow third-party package prefixes (such as {@code org/h2/} or
 * {@code jakarta/servlet/}), whereas user-supplied custom probe patterns are unconstrained:
 * a pattern like {@code java.**} would ask the agent to instrument classes inside {@code java.base}.
 *
 * <p>That is not merely discouraged; it cannot resolve: JDK classes are loaded by the bootstrap
 * class loader, which cannot see agent classes on the system class path. Any injected call to
 * {@code ProbeRuntime.onEnter} would immediately throw {@link NoClassDefFoundError} deep inside
 * the JVM and crash the process.
 *
 * <h2>Two Distinct Guard Stages</h2>
 *
 * <p>{@link #conflictOf} runs when loading custom probe definitions and rejects patterns whose
 * prefix overlaps forbidden JDK or profiler packages (e.g. {@code java.**}) with an explicit
 * explanation.
 *
 * <p>{@link #isForbidden} runs at class transformation time and checks whether the target class's
 * {@link ClassLoader} can actually resolve agent classes.
 *
 * <h2>Why ClassLoader Visibility Rather Than Package Prefixes</h2>
 *
 * <p>Blocking {@code javax/} by prefix previously blocked {@code javax.servlet.http.HttpServlet}
 * in Servlet 4 and earlier applications (Tomcat 9, Jetty 9), where {@code javax.servlet} is loaded
 * by the application class loader and can safely resolve agent classes. Conversely, enumerating
 * JDK-owned {@code javax.*} subpackages by hand is brittle across JDK releases.
 *
 * <p>Checking class loader visibility directly handles both cases where agent classes are
 * unreachable:
 * <ul>
 *   <li>{@code loader == null} (the bootstrap class loader, defining {@code java.base},
 *       {@code javax.naming}, {@code javax.management}, {@code javax.crypto}, etc.).</li>
 *   <li>{@code loader != null} whose parent delegation chain does not include the agent's own
 *       class loader (such as the platform class loader defining {@code java.sql},
 *       {@code javax.sql}, {@code javax.script}, and {@code javax.transaction.xa}, which is the
 *       parent of the system class loader).</li>
 * </ul>
 *
 * <h2>Bootstrap Whitelist Separation</h2>
 *
 * <p><b>User-defined probes never bypass this guard.</b> Built-in bootstrap probes ({@code files},
 * {@code sockets}, {@code processes}, {@code jndi}, {@code rmi}) use a separate hardcoded,
 * method-level whitelist ({@link BootstrapWhitelist}) backed by {@link BootstrapLayer}. Allowing
 * arbitrary user patterns into bootstrap classes could instrument methods relied upon by the
 * re-entrancy guard itself (such as {@code ThreadLocal.get} or {@code AtomicLong.incrementAndGet}),
 * causing non-terminating recursion that locks up the target JVM. See the 2026-08-31 bootstrap
 * class-path injection feasibility study under {@code plans/processed/}.
 */
public final class ProbeGuard {

    /** Internal JVM package prefix of the profiler itself. */
    private static final String SELF = "io/vlinx/profiler/";

    /**
     * Package prefixes (in JVM internal slash-separated form) that custom probe patterns may never enter.
     *
     * <p>Consulted only by {@link #conflictOf} when parsing probe definitions; runtime transformation
     * checks class loader visibility instead.
     *
     * <p>{@code io/vlinx/profiler/} is included to prevent infinite recursion from instrumenting
     * {@code ProbeRuntime} itself. Trailing slashes enforce package boundaries so packages such as
     * {@code javassist} or {@code javax} are not falsely matched by {@code java/}.
     */
    private static final String[] FORBIDDEN_PATTERNS = {
            "java/", "jdk/", "sun/", "com/sun/", SELF,
    };

    private ProbeGuard() {
    }

    /** Returns {@code true} if {@code internalClassName} (slash-separated) belongs to the profiler. */
    public static boolean isProfilerClass(String internalClassName) {
        return internalClassName != null && internalClassName.startsWith(SELF);
    }

    /**
     * Returns {@code true} if the specified class must not be instrumented through the standard
     * system-classpath probe runtime.
     *
     * @param loader            {@code loader} passed to {@code ClassFileTransformer.transform}
     *                          ({@code null} for the bootstrap class loader)
     * @param internalClassName JVM internal class name (slash-separated)
     * @return {@code true} if instrumentation is forbidden
     */
    public static boolean isForbidden(ClassLoader loader, String internalClassName) {
        if (internalClassName == null) {
            return true;
        }
        // Profiler classes live on the system class path and pass the loader visibility check,
        // so they must be excluded explicitly by name to avoid infinite recursion.
        if (isProfilerClass(internalClassName)) {
            return true;
        }
        return !seesAgentClasses(loader);
    }

    /**
     * Returns {@code true} if {@code loader} can delegate to the agent's own class loader.
     *
     * <p>Walks {@code loader}'s parent chain looking for {@code ProbeGuard.class.getClassLoader()}.
     * The chain is typically two or three hops deep (app loader -> platform loader), requiring only
     * a few pointer comparisons per loaded class.
     */
    public static boolean seesAgentClasses(ClassLoader loader) {
        if (loader == null) {
            return false;
        }
        ClassLoader agentLoader = ProbeGuard.class.getClassLoader();
        if (agentLoader == null) {
            // If the agent itself is on the bootstrap class path, every loader can resolve it.
            return true;
        }
        for (ClassLoader current = loader; current != null; current = current.getParent()) {
            if (current == agentLoader) {
                return true;
            }
        }
        return false;
    }

    /**
     * Explains for diagnostic logs why {@code loader} cannot resolve agent classes.
     */
    public static String loaderReason(ClassLoader loader) {
        if (loader == null) {
            return "class is loaded by the bootstrap class loader";
        }
        return "class is loaded by " + loader.getClass().getName()
                + ", which cannot access the agent class path";
    }

    /**
     * Checks whether {@code matcher}'s static prefix overlaps a forbidden package.
     *
     * @return the conflicting dot-separated package name, or {@code null} if allowed
     */
    public static String conflictOf(ClassMatcher matcher) {
        String prefix = matcher.prefix();
        for (String forbidden : FORBIDDEN_PATTERNS) {
            // Check both directions: pattern narrower than forbidden prefix (e.g. java.util.** in java/)
            // or pattern broader than forbidden prefix.
            if (prefix.startsWith(forbidden) || forbidden.startsWith(prefix)) {
                return forbidden.substring(0, forbidden.length() - 1).replace('/', '.');
            }
        }
        return null;
    }

    /** Returns a user-facing explanation of why {@code forbiddenPackage} cannot be targeted. */
    public static String reasonFor(String forbiddenPackage) {
        if ("io.vlinx.profiler".equals(forbiddenPackage)) {
            return "cannot instrument internal profiler classes (would cause infinite recursion)";
        }
        return "JDK classes are loaded by the bootstrap class loader and cannot resolve agent classes; "
                + "instrumenting them would trigger NoClassDefFoundError inside low-level JVM paths "
                + "and crash the target process";
    }
}
