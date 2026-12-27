package io.vlinx.profiler.agent.probe;

/**
 * JNDI probe: records directory lookup and bind operations grouped by JNDI name.
 *
 * <p>Payloads are the looked-up or bound JNDI names, such as
 * {@code rmi://127.0.0.1:18799/orderService} or {@code java:comp/env/jdbc/ds}.
 *
 * <h2>Bootstrap-layer requirement</h2>
 *
 * <p>{@code javax.naming.InitialContext} resides in the JDK {@code java.naming} module loaded by the
 * bootstrap/platform hierarchy, so this probe requires {@link BootstrapLayer} and is disabled by
 * default alongside {@code files} and {@code sockets}.
 *
 * <h2>Interception point</h2>
 *
 * <p>Intercepts {@code InitialContext.lookup(String)} and {@code bind}/{@code rebind(String, Object)},
 * which block synchronously across provider resolution and remote LDAP/RMI round trips.
 * {@code InitialContext} constructors are intentionally excluded because context creation is lazy.
 *
 * <h2>{@code String} overloads only</h2>
 *
 * <p>The {@code Name} overloads ({@code lookup(Name)}) are skipped because formatting a composite
 * {@code javax.naming.Name} requires invoking arbitrary {@code toString()} implementations on the
 * hot path.
 */
final class JndiProbe implements Probe, ProbeRegistry.PrefixHinted,
        ProbeRegistry.BootstrapZoned {

    static final int EVENT_LOOKUP = 0;
    static final int EVENT_BIND = 1;

    private static final String INITIAL_CONTEXT = "javax/naming/InitialContext";

    @Override
    public String name() {
        return "jndi";
    }

    @Override
    public String displayName() {
        return "JNDI";
    }

    /**
     * Report JNDI names without normalization.
     *
     * <p>{@link SocketAddressNormalizer} expects bare {@code host:port} strings without a URI scheme;
     * passing {@code rmi://127.0.0.1:1099/orderService} causes its IP-literal check to fail on the
     * leading scheme and collapse the first IPv4 octet ({@code rmi://{}.0.0.1:1099/...}), erroneously
     * merging unrelated IP addresses. Because JNDI names in practice form a small bounded set, raw
     * payloads avoid corruption without risking template explosion.
     */
    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{INITIAL_CONTEXT};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        return INITIAL_CONTEXT.equals(internalClassName);
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        if (!INITIAL_CONTEXT.equals(internalClassName)) {
            return null;
        }
        if ("lookup".equals(methodName)
                && "(Ljava/lang/String;)Ljava/lang/Object;".equals(descriptor)) {
            // Parameter 0 is already the JNDI name String; pass directly with zero allocation
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_LOOKUP, 0);
        }
        if (("bind".equals(methodName) || "rebind".equals(methodName))
                && "(Ljava/lang/String;Ljava/lang/Object;)V".equals(descriptor)) {
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_BIND, 0);
        }
        return null;
    }
}
