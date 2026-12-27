package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;

/**
 * RMI probe: records remote method invocations, grouped by {@code InterfaceName.methodName}.
 *
 * <p>Payloads have the form {@code OrderService.placeOrder}.
 *
 * <h2>Bootstrap class loader placement</h2>
 *
 * <p>The JDK's RMI client runtime resides under {@code sun.rmi} and is loaded by the bootstrap
 * class loader. Like {@code files} and {@code sockets}, this probe requires appending the probe
 * runtime to the bootstrap class loader search path and is disabled by default.
 *
 * <h2>Interception layer</h2>
 *
 * <p>Intercepts {@code sun.rmi.server.UnicastRef.invoke(Remote, Method, Object[], long)}, which
 * opens a connection, creates a {@code StreamRemoteCall}, serializes arguments, waits for the
 * remote peer, and deserializes the return value -- one complete synchronous remote round trip.
 *
 * <p>Generated dynamic proxy stubs are not intercepted directly because their class names vary at
 * runtime and they merely delegate to {@code UnicastRef.invoke}. The legacy
 * {@code invoke(RemoteCall)} overload is also omitted so old-style stubs are not double-counted.
 *
 * <h2>Client-only scope</h2>
 *
 * <p>Server-side dispatch ({@code sun.rmi.transport.Transport.serviceCall}) requires resolving
 * method hashes from the incoming serialization stream and is not instrumented in this version.
 */
final class RmiProbe implements Probe, ProbeRegistry.PrefixHinted,
        ProbeRegistry.BootstrapZoned {

    static final int EVENT_CALL = 0;

    private static final String UNICAST_REF = "sun/rmi/server/UnicastRef";

    @Override
    public String name() {
        return "rmi";
    }

    @Override
    public String displayName() {
        return "RMI";
    }

    /** Payloads are already {@code InterfaceName.methodName} templates with no literals to strip. */
    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{UNICAST_REF};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        // Subclass UnicastRef2 inherits invoke without overriding it, so matching UnicastRef suffices
        return UNICAST_REF.equals(internalClassName);
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        if (!UNICAST_REF.equals(internalClassName) || !"invoke".equals(methodName)) {
            return null;
        }
        if (!"(Ljava/rmi/Remote;Ljava/lang/reflect/Method;[Ljava/lang/Object;J)"
                .concat("Ljava/lang/Object;").equals(descriptor)) {
            return null;
        }
        // Resolve the payload from argument 1 (the java.lang.reflect.Method instance)
        return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_CALL, -1, 1);
    }

    /**
     * Formats {@code InterfaceName.methodName} from the target {@link Method}.
     *
     * <p>Calls only {@code getDeclaringClass()} and {@code getName()} -- simple field getters with
     * no side effects. Avoids {@code Method.toString()}, which formats full parameter signatures
     * and splits overloaded methods into verbose separate groups.
     */
    @Override
    public String resolvePayload(Object source) {
        if (!(source instanceof Method)) {
            return null;
        }
        Method method = (Method) source;
        Class<?> owner = method.getDeclaringClass();
        return owner == null ? method.getName()
                : owner.getSimpleName() + "." + method.getName();
    }
}
