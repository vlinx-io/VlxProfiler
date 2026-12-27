package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Web services probe: records SOAP call durations on both client and server sides.
 *
 * <p>Covers JAX-WS / Jakarta XML Web Services (WSDL-defined operations over XML/HTTP)
 * implemented by Metro {@code jaxws-rt}.
 *
 * <p>Payloads are formatted as {@code InterfaceName.methodName} (for example,
 * {@code OrderService.placeOrder}), with separate event types for client and server calls.
 *
 * <h2>Client interception point</h2>
 *
 * <p>{@code com.sun.xml.ws.client.sei.SyncMethodHandler.invoke(Object, Object[])}.
 * Service endpoint proxies are backed by {@code SEIStub} ({@code InvocationHandler}),
 * which dispatches each method to a dedicated handler:
 *
 * <pre>
 *   SEIStub.invoke(proxy, method, args) -> methodHandlers.get(method).invoke(...)
 *   SyncMethodHandler.invoke(...)       -> databinding.serializeRequest(...)   (args to XML)
 *                                          SEIStub.doProcess(...)              (send &amp; wait)
 *                                          databinding.deserializeResponse(...) (XML to object)
 *   Stub.process(packet, ...)           -> Fiber.runSync(tube, packet)         (blocks here)
 * </pre>
 *
 * <p>{@code Fiber.runSync} executes the full transport pipeline synchronously, including the
 * network round-trip. Intercepting {@code SyncMethodHandler.invoke} measures XML request
 * serialization + round-trip + response deserialization, matching the wall-clock latency
 * experienced by the caller.
 *
 * <p><b>Why not outer {@code SEIStub.invoke}:</b> both synchronous and asynchronous calls pass
 * through {@code SEIStub.invoke}. An asynchronous call returns a {@code Response} handle in a
 * few microseconds, so instrumenting {@code SEIStub.invoke} would record a spurious microsecond
 * client event alongside the paired asynchronous round-trip event. Instrumenting one layer down
 * cleanly separates {@code SyncMethodHandler} from {@code AsyncMethodHandler}.
 *
 * <p>{@code Fiber.start(...)} is intentionally not instrumented because it returns as soon as
 * the request is enqueued.
 *
 * <h2>Asynchronous client calls</h2>
 *
 * <p>Generated JAX-WS service interfaces expose two async overloads (polling {@code Response<T>}
 * and callback {@code Future<?>}), both routed through
 * {@code AsyncMethodHandler.doInvoke(proxy, args, callback)}, which creates and returns an
 * {@code AsyncResponseImpl}.
 *
 * <p>We use {@linkplain InterceptPlan#KIND_ASYNC_BEGIN async pairing}: {@code doInvoke} binds
 * the start timestamp to the returned {@code AsyncResponseImpl}, and completion at
 * {@code AsyncResponseImpl.set(result, exception)} resolves it by receiver identity to record
 * the full round-trip duration.
 *
 * <h2>Server interception point</h2>
 *
 * <p>{@code com.sun.xml.ws.server.sei.SEIInvokerTube.processRequest(Packet)}, which performs:
 *
 * <pre>
 *   databinding.deserializeRequest(packet)  (request XML to method &amp; arguments)
 *   invoker.invoke(packet, method, args)    (user endpoint method)
 *   databinding.serializeResponse(call)     (return value to response XML)
 * </pre>
 *
 * <p>All three steps run synchronously, capturing XML marshalling/unmarshalling overhead
 * alongside the business endpoint method execution.
 *
 * <h2>Known limitation</h2>
 *
 * <p>Raw XML {@code Dispatch} clients bypass SEI method handlers and carry no Java
 * {@link Method} metadata to derive an operation name from, so they are not captured.
 */
final class WebServiceProbe implements Probe, ProbeRegistry.PrefixHinted {

    /** Matches {@code ProbeTransformer.RECEIVER_ARG}: resolve payload from {@code this}. */
    private static final int RECEIVER_ARG = -2;

    /** Synchronous client SOAP call. */
    static final int EVENT_CLIENT = 0;
    /** Server SOAP request handling. */
    static final int EVENT_SERVER = 1;
    /** Asynchronous client SOAP call paired across threads for full round-trip latency. */
    static final int EVENT_CLIENT_ASYNC = 2;

    private static final String SYNC_HANDLER = "com/sun/xml/ws/client/sei/SyncMethodHandler";
    private static final String ASYNC_HANDLER = "com/sun/xml/ws/client/sei/AsyncMethodHandler";
    private static final String ASYNC_RESPONSE = "com/sun/xml/ws/client/AsyncResponseImpl";
    private static final String SEI_INVOKER_TUBE = "com/sun/xml/ws/server/sei/SEIInvokerTube";

    /** {@code SyncMethodHandler.invoke(Object, Object[])} -- synchronous client entry point. */
    private static final String SYNC_INVOKE_DESC =
            "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;";
    /** {@code AsyncMethodHandler.doInvoke(Object, Object[], AsyncHandler)} -- async client entry point. */
    private static final String ASYNC_INVOKE_DESC =
            "(Ljava/lang/Object;[Ljava/lang/Object;Ljakarta/xml/ws/AsyncHandler;)"
                    + "Ljakarta/xml/ws/Response;";
    /** {@code AsyncResponseImpl.set(T, Throwable)} -- async client completion point. */
    private static final String SET_DESC = "(Ljava/lang/Object;Ljava/lang/Throwable;)V";

    /**
     * Caches the {@code protected Method method} field on Metro {@code MethodHandler} subclasses.
     *
     * <p>Metro's {@code MethodHandler} hierarchy exposes no getter for {@code method}, and
     * without it all operations on a service would collapse into a bare handler class name.
     * Reading the immutable {@link Method} field is side-effect-free.
     */
    private static final ClassValue<Field> METHOD_FIELDS = new ClassValue<Field>() {
        @Override
        protected Field computeValue(Class<?> type) {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField("method");
                    if (field.getType() == Method.class) {
                        field.setAccessible(true);
                        return field;
                    }
                } catch (Throwable ignored) {
                    // Not declared on this class; continue walking up the hierarchy.
                }
            }
            return null;
        }
    };

    /** Per-class cached reflective accessors for extracting the SOAP operation name from a {@code Packet}. */
    private static final ClassValue<PacketAccessor> PACKETS = new ClassValue<PacketAccessor>() {
        @Override
        protected PacketAccessor computeValue(Class<?> type) {
            return PacketAccessor.of(type);
        }
    };

    @Override
    public String name() {
        return "webservices";
    }

    @Override
    public String displayName() {
        return "Web services";
    }

    /** Payloads are already template names ({@code Interface.method}) with no literals to normalize. */
    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{SYNC_HANDLER, ASYNC_HANDLER, ASYNC_RESPONSE, SEI_INVOKER_TUBE};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        return SYNC_HANDLER.equals(internalClassName)
                || ASYNC_HANDLER.equals(internalClassName)
                || ASYNC_RESPONSE.equals(internalClassName)
                || SEI_INVOKER_TUBE.equals(internalClassName);
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        // Skip abstract, native, bridge, and synthetic methods to avoid invalid bytecode or duplicate events.
        if ((access & 0x0400) != 0 || (access & 0x0100) != 0
                || (access & 0x0040) != 0 || (access & 0x1000) != 0) {
            return null;
        }
        if (SYNC_HANDLER.equals(internalClassName) && "invoke".equals(methodName)
                && SYNC_INVOKE_DESC.equals(descriptor)) {
            // Resolve payload from receiver (the handler holds the target java.lang.reflect.Method).
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_CLIENT, -1,
                    RECEIVER_ARG);
        }
        if (ASYNC_HANDLER.equals(internalClassName) && "doInvoke".equals(methodName)
                && ASYNC_INVOKE_DESC.equals(descriptor)) {
            // Pair on the returned AsyncResponseImpl, which becomes `this` at completion time.
            return new InterceptPlan(InterceptPlan.KIND_ASYNC_BEGIN, EVENT_CLIENT_ASYNC, -1,
                    RECEIVER_ARG);
        }
        if (ASYNC_RESPONSE.equals(internalClassName) && "set".equals(methodName)
                && SET_DESC.equals(descriptor)) {
            // Invoked once the async response arrives (whether normal result or exception).
            return new InterceptPlan(InterceptPlan.KIND_ASYNC_END, EVENT_CLIENT_ASYNC, -1, -1)
                    .asyncKey(InterceptPlan.ASYNC_KEY_RECEIVER);
        }
        if (SEI_INVOKER_TUBE.equals(internalClassName) && "processRequest".equals(methodName)
                && descriptor.startsWith("(Lcom/sun/xml/ws/api/message/Packet;")) {
            // Resolve payload from the first argument (the inbound Packet).
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_SERVER, -1, 0);
        }
        return null;
    }

    /**
     * Resolves the operation description for an intercepted SOAP call.
     *
     * <p>Client hooks receive the {@code MethodHandler} instance; server hooks receive the
     * inbound {@code Packet}.
     */
    @Override
    public String resolvePayload(int eventType, Object source) {
        if (source == null) {
            return null;
        }
        if (eventType == EVENT_CLIENT || eventType == EVENT_CLIENT_ASYNC) {
            return methodNameOf(source);
        }
        return operationOf(source);
    }

    /**
     * Extracts {@code SimpleClassName.methodName} from a {@code MethodHandler} or {@link Method}.
     *
     * <p>Reads only {@code getDeclaringClass()} and {@code getName()} rather than {@code toString()}
     * to keep payload strings compact and group overloaded methods together.
     */
    private static String methodNameOf(Object handler) {
        Method method;
        if (handler instanceof Method) {
            method = (Method) handler;
        } else {
            Field field = METHOD_FIELDS.get(handler.getClass());
            if (field == null) {
                return null;
            }
            try {
                Object value = field.get(handler);
                if (!(value instanceof Method)) {
                    return null;
                }
                method = (Method) value;
            } catch (Throwable t) {
                return null;
            }
        }
        Class<?> owner = method.getDeclaringClass();
        return owner == null ? method.getName()
                : owner.getSimpleName() + "." + method.getName();
    }

    /**
     * Extracts the SOAP operation name from a Metro {@code Packet}.
     *
     * <p>Tries {@code getWSDLOperation()} first (most accurate when already populated by prior
     * dispatch tubes), then falls back to {@code getMessage().getPayloadLocalPart()} (the root
     * body element name, which equals the operation name under default doc/lit wrapped conventions).
     *
     * <h2>Memoized envelope header parsing</h2>
     *
     * <p>In Metro 4.0.3, calling {@code getWSDLOperation()} or
     * {@code StreamMessage.getPayloadLocalPart()} for the first time parses and caches the SOAP
     * envelope header. Although probes normally restrict themselves to pure getters, this is safe:
     *
     * <ul>
     *   <li>The parsed envelope header is memoized on the {@code Packet}/{@code Message} without
     *       consuming the payload stream needed by endpoint code.</li>
     *   <li>{@code processRequest} immediately calls {@code deserializeRequest(packet)} next,
     *       which requires parsing the envelope anyway.</li>
     *   <li>All reflective calls are guarded by try-catch so errors never escape into user code.</li>
     * </ul>
     *
     * <p>Note on timing: because payload resolution runs inside {@code ProbeRuntime.onEnterObject}
     * right before the start timestamp is taken, the small envelope-header parse time is excluded
     * from the recorded server event duration.
     */
    private static String operationOf(Object packet) {
        PacketAccessor accessor = PACKETS.get(packet.getClass());
        if (accessor.wsdlOperation != PayloadAccessors.NONE) {
            Object qname = invoke(accessor.wsdlOperation, packet);
            if (qname != null) {
                Method localPart = PayloadAccessors.find(qname.getClass(), "getLocalPart", true);
                String name = localPart == PayloadAccessors.NONE ? null
                        : PayloadAccessors.stringify(invoke(localPart, qname));
                if (name != null) {
                    return name;
                }
            }
        }
        if (accessor.message != PayloadAccessors.NONE) {
            Object message = invoke(accessor.message, packet);
            if (message != null) {
                Method local = PayloadAccessors.find(message.getClass(),
                        "getPayloadLocalPart", true);
                if (local != PayloadAccessors.NONE) {
                    return PayloadAccessors.stringify(invoke(local, message));
                }
            }
        }
        return null;
    }

    private static Object invoke(Method method, Object target) {
        try {
            return method.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Cached reflective methods on {@code Packet}; missing methods remain {@link PayloadAccessors#NONE}. */
    private static final class PacketAccessor {
        final Method wsdlOperation;
        final Method message;

        PacketAccessor(Method wsdlOperation, Method message) {
            this.wsdlOperation = wsdlOperation;
            this.message = message;
        }

        static PacketAccessor of(Class<?> type) {
            return new PacketAccessor(
                    PayloadAccessors.find(type, "getWSDLOperation", false),
                    PayloadAccessors.find(type, "getMessage", false));
        }
    }
}
