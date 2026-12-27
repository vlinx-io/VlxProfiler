package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.trace.Traceparent;

import java.lang.reflect.Method;

/**
 * HTTP client probe: records outbound HTTP requests made by this process.
 *
 * <p>Pairs with {@link HttpServerProbe}: while the server probe identifies which inbound endpoints
 * are slow, the client probe identifies which downstream dependencies account for that latency.
 *
 * <p>Payloads have the form {@code GET http://inventory/api/stock/{}}. Path segments containing IDs
 * are normalized just like server URLs, while the target host name is preserved so latency remains
 * broken down per downstream service.
 *
 * <p>Covers Apache HttpClient 4/5, OkHttp, and Spring HTTP clients. {@code HttpURLConnection} in
 * {@code java.base} is intentionally omitted so default probes do not require bootstrap class-loader
 * instrumentation.
 */
final class HttpClientProbe implements Probe, ProbeRegistry.PrefixHinted {

    static final int EVENT_REQUEST = 0;

    /** Cached reflective getters for extracting HTTP method and URI per concrete request/call class. */
    private static final ClassValue<Accessor> ACCESSORS = new ClassValue<Accessor>() {
        @Override
        protected Accessor computeValue(Class<?> type) {
            return Accessor.of(type);
        }
    };

    @Override
    public String name() {
        return "httpclient";
    }

    @Override
    public String displayName() {
        return "HTTP Client";
    }

    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_URL;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{
                // Apache HttpClient 4 and 5
                "org/apache/http/impl/client/", "org/apache/hc/client5/http/impl/",
                // OkHttp
                "okhttp3/",
                // Spring HTTP clients
                "org/springframework/web/client/", "org/springframework/http/client/",
        };
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        for (String prefix : classPrefixes()) {
            if (internalClassName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        if ((access & 0x0400) != 0 || (access & 0x0100) != 0) {
            return null;
        }

        // Apache HttpClient: execute / doExecute with the request object in the parameter list.
        // Locate the request parameter by type rather than a fixed index because overloads vary
        // (e.g. an optional leading HttpHost parameter).
        if ("execute".equals(methodName) || "doExecute".equals(methodName)) {
            int requestArg = indexOfRequestArg(descriptor);
            if (requestArg >= 0) {
                return new InterceptPlan(KIND_PAYLOAD_ONLY, EVENT_REQUEST, -1, requestArg);
            }
        }

        // OkHttp: RealCall.execute() takes no parameters; the Request is held on 'this'.
        if ("okhttp3/internal/connection/RealCall".equals(internalClassName)
                && ("execute".equals(methodName) || "getResponseWithInterceptorChain"
                        .equals(methodName))) {
            return new InterceptPlan(KIND_PAYLOAD_ONLY, EVENT_REQUEST, -1, RECEIVER_ARG);
        }

        return null;
    }

    /** Short alias for {@link InterceptPlan#KIND_PAYLOAD}. */
    private static final int KIND_PAYLOAD_ONLY = InterceptPlan.KIND_PAYLOAD;
    /** Sentinel indicating that the payload source object is the receiver ({@code this}). */
    static final int RECEIVER_ARG = -2;

    /**
     * Find the parameter index of the HTTP request object in {@code descriptor} by type name.
     *
     * @return zero-based parameter index, or {@code -1} if no request parameter is present
     */
    private static int indexOfRequestArg(String descriptor) {
        int end = descriptor.indexOf(')');
        if (end < 0) {
            return -1;
        }
        int index = 0;
        int i = 1;
        while (i < end) {
            char c = descriptor.charAt(i);
            if (c == 'L') {
                int semi = descriptor.indexOf(';', i);
                if (semi < 0 || semi > end) {
                    return -1;
                }
                String type = descriptor.substring(i + 1, semi);
                if (isRequestType(type)) {
                    return index;
                }
                i = semi + 1;
            } else if (c == '[') {
                i++;
                continue;   // Array dimension prefix is part of the current parameter's type
            } else {
                i++;        // Single-character primitive descriptor
            }
            index++;
        }
        return -1;
    }

    private static boolean isRequestType(String internalName) {
        // Match only *Request types (excluding HttpContext, HttpHost, etc.).
        if (!internalName.endsWith("Request")) {
            return false;
        }
        return internalName.startsWith("org/apache/http/")
                || internalName.startsWith("org/apache/hc/")
                || internalName.startsWith("okhttp3/")
                || internalName.startsWith("org/springframework/");
    }

    /**
     * Resolve {@code "METHOD URI"} from the intercepted request or call object using pure no-arg
     * getters without touching the request body.
     */
    @Override
    public String resolvePayload(Object source) {
        if (source == null) {
            return null;
        }
        Accessor accessor = ACCESSORS.get(source.getClass());
        Object request = source;
        if (accessor.request != null) {
            // OkHttp Call: unwrap the underlying Request first
            request = invoke(accessor.request, source);
            if (request == null) {
                return null;
            }
            accessor = ACCESSORS.get(request.getClass());
        }
        if (accessor.uri == null) {
            return null;
        }
        Object uri = invoke(accessor.uri, request);
        if (uri == null) {
            return null;
        }
        Object method = accessor.method == null ? null : invoke(accessor.method, request);
        return method == null ? uri.toString() : method + " " + uri;
    }

    private static Object invoke(Method method, Object target) {
        try {
            return method.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Outbound distributed tracing boundary for client HTTP calls. */
    @Override
    public int traceKind() {
        return TRACE_CLIENT;
    }

    /**
     * Inject {@code traceparent} into an outbound HTTP request when the request headers are mutable.
     *
     * <ul>
     *   <li>{@code setHeader(String, String)} / {@code (String, Object)} on mutable requests such as
     *       Apache HttpClient 4 and 5 {@code HttpMessage}.</li>
     *   <li>{@code getHeaders()} followed by {@code set}/{@code add}/{@code put} on Spring request
     *       wrappers.</li>
     * </ul>
     *
     * <p>Immutable request objects (such as OkHttp {@code Request}) are never mutated via private-field
     * reflection; if call-site instrumentation already attached {@code traceparent} prior to
     * {@code client.newCall(request)}, {@link #carriesTraceparent} reports success, otherwise
     * {@code false} is returned and counted in {@code TraceContext.injectFailedCount()}.
     */
    @Override
    public boolean writeTraceparent(Object target, String traceparent) {
        if (target == null || traceparent == null) {
            return false;
        }
        // Unwrap OkHttp Call -> Request using the shared Accessor cache.
        Object request = target;
        Accessor accessor = ACCESSORS.get(target.getClass());
        if (accessor.request != null) {
            Object inner = invoke(accessor.request, target);
            if (inner != null) {
                request = inner;
            }
        }
        if (INJECTORS.get(request.getClass()).write(request, traceparent)) {
            return true;
        }
        // Immutable requests (e.g. OkHttp Request) may already carry traceparent injected at the
        // client.newCall(request) call site; recognize it so it is not counted as an injection failure.
        return carriesTraceparent(request);
    }

    /**
     * Check whether {@code request} already carries a {@code traceparent} header (via a public
     * {@code String header(String)} or {@code String getHeader(String)} method such as OkHttp's).
     */
    private static boolean carriesTraceparent(Object request) {
        Method reader = HEADER_READERS.get(request.getClass());
        if (reader == null) {
            return false;
        }
        try {
            return reader.invoke(request, Traceparent.HEADER) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static final ClassValue<Method> HEADER_READERS = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            for (String name : new String[]{"header", "getHeader"}) {
                for (Class<?> candidate = type; candidate != null;
                        candidate = candidate.getSuperclass()) {
                    if (!java.lang.reflect.Modifier.isPublic(candidate.getModifiers())) {
                        continue;
                    }
                    try {
                        Method found = candidate.getMethod(name, String.class);
                        if (found.getReturnType() == String.class) {
                            return found;
                        }
                    } catch (NoSuchMethodException ignored) {
                        // Try next candidate method name or superclass
                    }
                }
            }
            return null;
        }
    };

    private static final ClassValue<Injector> INJECTORS = new ClassValue<Injector>() {
        @Override
        protected Injector computeValue(Class<?> type) {
            return Injector.of(type);
        }
    };

    /** Reflective strategy for setting a request header on a given request class, or {@link #NONE}. */
    private static final class Injector {
        static final Injector NONE = new Injector(null, null, null);

        /** Direct setter on the request object: {@code setHeader(String, String/Object)}. */
        final Method setHeader;
        /** Header-map getter followed by a two-arg setter on the returned headers collection. */
        final Method getHeaders;
        final Method headersSet;

        Injector(Method setHeader, Method getHeaders, Method headersSet) {
            this.setHeader = setHeader;
            this.getHeaders = getHeaders;
            this.headersSet = headersSet;
        }

        boolean write(Object target, String value) {
            try {
                if (setHeader != null) {
                    setHeader.invoke(target, Traceparent.HEADER, value);
                    return true;
                }
                if (getHeaders != null && headersSet != null) {
                    Object headers = getHeaders.invoke(target);
                    if (headers == null) {
                        return false;
                    }
                    headersSet.invoke(headers, Traceparent.HEADER, value);
                    return true;
                }
            } catch (Throwable t) {
                // Request already dispatched or read-only headers view
                return false;
            }
            return false;
        }

        static Injector of(Class<?> type) {
            Method direct = findTwoArg(type, "setHeader", "addHeader");
            if (direct != null) {
                return new Injector(direct, null, null);
            }
            Method headers = HttpClientProbe.Accessor.findAny(type, "getHeaders");
            if (headers == null) {
                return NONE;
            }
            Method write = findTwoArg(headers.getReturnType(), "set", "add", "put");
            return write == null ? NONE : new Injector(null, headers, write);
        }

        /**
         * Locate a public two-argument header-mutating method on a public superclass or interface
         * so package-private implementation classes do not trigger {@link IllegalAccessException}.
         */
        static Method findTwoArg(Class<?> type, String... names) {
            for (String name : names) {
                for (Class<?> candidate = type; candidate != null;
                        candidate = candidate.getSuperclass()) {
                    Method found = lookupTwoArg(candidate, name);
                    if (found != null) {
                        return found;
                    }
                    for (Class<?> iface : candidate.getInterfaces()) {
                        found = lookupTwoArg(iface, name);
                        if (found != null) {
                            return found;
                        }
                    }
                }
            }
            return null;
        }

        /**
         * Match either {@code (String, String)} (Apache HttpClient 4) or {@code (String, Object)}
         * (Apache HttpClient 5 {@code HttpMessage.setHeader}).
         */
        private static Method lookupTwoArg(Class<?> owner, String name) {
            if (!java.lang.reflect.Modifier.isPublic(owner.getModifiers())) {
                return null;
            }
            try {
                return owner.getMethod(name, String.class, String.class);
            } catch (NoSuchMethodException ignored) {
                // Fall through to (String, Object)
            }
            try {
                return owner.getMethod(name, String.class, Object.class);
            } catch (NoSuchMethodException e) {
                return null;
            }
        }
    }

    /** Cached URI/method getters for a request class (or unwrapping getter for an OkHttp {@code Call}). */
    private static final class Accessor {
        /** Present on wrapper types such as OkHttp {@code Call} to obtain the underlying request. */
        final Method request;
        final Method uri;
        final Method method;

        Accessor(Method request, Method uri, Method method) {
            this.request = request;
            this.uri = uri;
            this.method = method;
        }

        static Accessor of(Class<?> type) {
            Method uri = findAny(type, "getUri", "getURI", "getRequestUri", "url", "getRequestLine");
            Method verb = findAny(type, "getMethod", "method");
            if (uri != null) {
                return new Accessor(null, uri, verb);
            }
            // No URI getter directly on this class; check whether it wraps a request (e.g. OkHttp Call)
            Method request = findAny(type, "request", "getRequest", "getOriginal");
            return new Accessor(request, null, null);
        }

        /**
         * Find a public no-arg non-void method declared on a public class or interface in {@code type}'s
         * hierarchy to avoid {@link IllegalAccessException} on package-private implementations.
         */
        static Method findAny(Class<?> type, String... names) {
            for (String name : names) {
                for (Class<?> candidate = type; candidate != null;
                        candidate = candidate.getSuperclass()) {
                    Method found = lookup(candidate, name);
                    if (found != null) {
                        return found;
                    }
                    for (Class<?> iface : candidate.getInterfaces()) {
                        found = lookup(iface, name);
                        if (found != null) {
                            return found;
                        }
                    }
                }
            }
            return null;
        }

        private static Method lookup(Class<?> owner, String name) {
            if (!java.lang.reflect.Modifier.isPublic(owner.getModifiers())) {
                return null;
            }
            try {
                Method m = owner.getMethod(name);
                return m.getParameterCount() == 0 && m.getReturnType() != void.class ? m : null;
            } catch (NoSuchMethodException e) {
                return null;
            }
        }
    }
}
