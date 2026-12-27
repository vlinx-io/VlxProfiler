package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.trace.Traceparent;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * HTTP server probe: splits the Call Tree by normalized inbound request URI.
 *
 * <p>Splitting separates request handling per URL template so slow endpoints get dedicated subtrees
 * rather than collapsing all traffic into a single container worker-thread stack.
 *
 * <p>Aligned with JProfiler's unified HTTP Server probe covering both {@code javax.servlet} and
 * {@code jakarta.servlet} containers.
 */
final class HttpServerProbe implements Probe, ProbeRegistry.PrefixHinted {

    static final int EVENT_REQUEST = 0;

    /**
     * Cached reflective {@code getRequestURI} and {@code getMethod} handles per concrete request class.
     *
     * <p>Servlet interfaces live in the target application's class loader and cannot be referenced
     * directly by the agent at compile time. {@link ClassValue} ties cache entries to the request
     * class lifecycle so application class loaders are never pinned in memory on undeploy.
     */
    private static final ClassValue<Accessor> ACCESSORS = new ClassValue<Accessor>() {
        @Override
        protected Accessor computeValue(Class<?> type) {
            return Accessor.of(type);
        }
    };

    /** Cached URI and HTTP verb getters for a request class, or {@link #EMPTY} if unavailable. */
    private static final class Accessor {
        static final Accessor EMPTY = new Accessor(null, null);

        final Method uri;
        final Method method;

        Accessor(Method uri, Method method) {
            this.uri = uri;
            this.method = method;
        }

        static Accessor of(Class<?> type) {
            Method uri = find(type, "getRequestURI");
            if (uri == null) {
                return EMPTY;
            }
            return new Accessor(uri, find(type, "getMethod"));
        }

        /**
         * Resolve a public no-arg method from a public interface implemented by {@code type}.
         *
         * <p>Looking up directly on concrete container classes (such as package-private Tomcat
         * {@code RequestFacade} implementations) can fail access checks on invocation; resolving on
         * the declaring public Servlet interface avoids {@link IllegalAccessException}.
         */
        static Method find(Class<?> type, String name) {
            for (Class<?> iface : allInterfaces(type)) {
                try {
                    Method m = iface.getMethod(name);
                    if (Modifier.isPublic(iface.getModifiers())) {
                        return m;
                    }
                } catch (NoSuchMethodException ignored) {
                    // Interface does not declare this method; try next
                }
            }
            return null;
        }

        static List<Class<?>> allInterfaces(Class<?> type) {
            List<Class<?>> out = new ArrayList<>();
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                collect(c.getInterfaces(), out);
            }
            return out;
        }

        private static void collect(Class<?>[] ifaces, List<Class<?>> out) {
            for (Class<?> iface : ifaces) {
                if (out.contains(iface)) {
                    continue;
                }
                out.add(iface);
                collect(iface.getInterfaces(), out);
            }
        }
    }

    @Override
    public boolean isSplit() {
        return true;
    }

    /** Inbound distributed tracing boundary for server HTTP requests. */
    @Override
    public int traceKind() {
        return TRACE_SERVER;
    }

    /**
     * Extract {@code traceparent} from the inbound {@code HttpServletRequest} via
     * {@code getHeader(String)} without touching the request body.
     */
    @Override
    public String readTraceparent(Object source) {
        if (source == null) {
            return null;
        }
        Method getHeader = HEADER_ACCESSORS.get(source.getClass());
        if (getHeader == NO_HEADER) {
            return null;
        }
        try {
            Object value = getHeader.invoke(source, Traceparent.HEADER);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Sentinel cached when a request class does not expose {@code getHeader(String)}. */
    private static final Method NO_HEADER = noHeaderPlaceholder();

    private static Method noHeaderPlaceholder() {
        try {
            return HttpServerProbe.class.getDeclaredMethod("noHeaderPlaceholder");
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final ClassValue<Method> HEADER_ACCESSORS = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            for (Class<?> iface : Accessor.allInterfaces(type)) {
                if (!Modifier.isPublic(iface.getModifiers())) {
                    continue;
                }
                try {
                    return iface.getMethod("getHeader", String.class);
                } catch (NoSuchMethodException ignored) {
                    // Try next public interface
                }
            }
            return NO_HEADER;
        }
    };

    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_URL;
    }

    /**
     * Extract {@code "METHOD /path"} (e.g. {@code "GET /user/123"}) for URL normalization using only
     * read-only Servlet getters ({@code getRequestURI()} and {@code getMethod()}).
     */
    @Override
    public String resolvePayload(Object source) {
        if (source == null) {
            return null;
        }
        Accessor accessor = ACCESSORS.get(source.getClass());
        if (accessor.uri == null) {
            return null;
        }
        Object uri = invoke(accessor.uri, source);
        if (!(uri instanceof String)) {
            return null;
        }
        Object method = accessor.method == null ? null : invoke(accessor.method, source);
        return method instanceof String ? method + " " + uri : (String) uri;
    }

    private static Object invoke(Method method, Object target) {
        try {
            return method.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public String name() {
        return "http";
    }

    @Override
    public String displayName() {
        return "HTTP Server";
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{
                "javax/servlet/", "jakarta/servlet/",
                "org/apache/catalina/", "org/eclipse/jetty/", "io/undertow/",
                "org/springframework/web/servlet/",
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
        // Standard Servlet entry point: service(ServletRequest, ServletResponse).
        // Pass payloadObjectArgIndex = 0 so the runtime resolves the URI from the request object.
        boolean isServletService = "service".equals(methodName)
                && (descriptor.contains("Ljavax/servlet/ServletRequest;")
                    || descriptor.contains("Ljakarta/servlet/ServletRequest;")
                    || descriptor.contains("Ljavax/servlet/http/HttpServletRequest;")
                    || descriptor.contains("Ljakarta/servlet/http/HttpServletRequest;"));
        if (isServletService) {
            return new InterceptPlan(InterceptPlan.KIND_SPLIT, EVENT_REQUEST, -1, 0);
        }
        return null;
    }
}
