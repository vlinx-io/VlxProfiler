package io.vlinx.profiler.agent.trace;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;

/**
 * Replaces an immutable HTTP request instance with a copy carrying a {@code traceparent} header.
 *
 * <h2>Why copying is necessary</h2>
 *
 * <p>Both OkHttp's {@code Request} and {@code java.net.http.HttpRequest} are immutable and expose
 * no mutator for headers. Mutating private fields via reflection would risk breaking application
 * request invariants, so instead we rewrite the <b>application call site</b>:
 *
 * <pre>
 *   Before: client.send(request, handler)
 *   After:  client.send(TraceInject.withHeader(request), handler)
 * </pre>
 *
 * <p>The copy is built exclusively through each library's public builder API (OkHttp's
 * {@code request.newBuilder()} and JDK's {@code HttpRequest.newBuilder(request, filter)}),
 * preserving HTTP method, URI, body, timeout, version, and existing headers.
 *
 * <h2>Trade-offs</h2>
 *
 * <p>First, the downstream client receives a new request object rather than the exact reference
 * constructed by application code (rarely observable because request objects are immutable value
 * objects, unless compared with {@code ==}).
 *
 * <p>Second, the injected {@code traceparent} references the <b>enclosing active span</b> at the
 * call site rather than the client span opened later inside {@code RealCall.execute()}. The trace
 * ID matches and the parent span ID points to a real ancestor span in this process, one level
 * coarser than mutable-request HTTP clients.
 *
 * <p>Third, enabling this path installs a call-site bytecode transformer on application classes
 * when {@code trace=true}; pass {@code traceinject=off} to disable call-site rewriting.
 */
public final class TraceInject {

    /** Internal class name referenced by injected bytecode; keep in sync with {@link TraceInjectSites}. */
    public static final String INTERNAL_NAME = "io/vlinx/profiler/agent/trace/TraceInject";
    public static final String WITH_HEADER_DESC = "(Ljava/lang/Object;)Ljava/lang/Object;";

    /**
     * Separate counters for call-site request copies and copy failures.
     *
     * <p>Kept distinct from {@link TraceContext} counters so OkHttp calls are not double-counted
     * when the HTTP client probe subsequently observes the copied request inside {@code RealCall.execute()}.
     */
    private static final AtomicLong copied = new AtomicLong();
    private static final AtomicLong failed = new AtomicLong();

    public static long copiedCount() {
        return copied.get();
    }

    public static long failedCount() {
        return failed.get();
    }

    /** Resets counters (intended for unit tests). */
    public static void reset() {
        copied.set(0);
        failed.set(0);
    }

    private TraceInject() {
    }

    /**
     * Returns a copy of {@code request} with the active {@code traceparent} header set.
     *
     * <p>Returns {@code request} unchanged on any unsupported type, missing active span, or
     * unexpected error; this method sits directly on application call sites and must never throw.
     */
    public static Object withHeader(Object request) {
        if (request == null || !TraceContext.isEnabled()) {
            return request;
        }
        try {
            String traceparent = TraceContext.currentTraceparent();
            if (traceparent == null) {
                // No active span on this thread; nothing to propagate and not a failure.
                return request;
            }
            Copier copier = COPIERS.get(request.getClass());
            if (copier == Copier.NONE) {
                failed.incrementAndGet();
                return request;
            }
            Object copy = copier.copy(request, traceparent);
            if (copy == null) {
                failed.incrementAndGet();
                return request;
            }
            copied.incrementAndGet();
            return copy;
        } catch (Throwable ignored) {
            return request;
        }
    }

    private static final ClassValue<Copier> COPIERS = new ClassValue<Copier>() {
        @Override
        protected Copier computeValue(Class<?> type) {
            return Copier.of(type);
        }
    };

    /** Retains all existing headers when calling {@code HttpRequest.newBuilder(HttpRequest, BiPredicate)}. */
    private static final BiPredicate<String, String> KEEP_ALL = (name, value) -> true;

    /**
     * Reflective builder strategy for copying an immutable request with an updated header.
     *
     * <p>Matches explicit class names rather than duck-typing {@code newBuilder()}:
     * {@code java.net.http.HttpRequest} also defines a <b>static</b> no-arg {@code newBuilder()}
     * that creates a blank builder, which would silently drop the URI and body if invoked by mistake.
     */
    private static final class Copier {
        static final Copier NONE = new Copier(null, null, null, null);

        /** OkHttp instance method {@code Request.newBuilder()}. */
        private final Method newBuilder;
        /** JDK static method {@code HttpRequest.newBuilder(HttpRequest, BiPredicate)}. */
        private final Method copyBuilder;
        private final Method header;
        private final Method build;

        Copier(Method newBuilder, Method copyBuilder, Method header, Method build) {
            this.newBuilder = newBuilder;
            this.copyBuilder = copyBuilder;
            this.header = header;
            this.build = build;
        }

        Object copy(Object request, String traceparent) throws Exception {
            Object builder = newBuilder != null
                    ? newBuilder.invoke(request)
                    : copyBuilder.invoke(null, request, KEEP_ALL);
            if (builder == null) {
                return null;
            }
            // header(name, value) replaces any existing header of the same name so retried
            // requests do not accumulate duplicate traceparent headers (invalid per W3C spec).
            header.invoke(builder, Traceparent.HEADER, traceparent);
            return build.invoke(builder);
        }

        static Copier of(Class<?> type) {
            try {
                if (named(type, "okhttp3.Request")) {
                    Method newBuilder = type.getMethod("newBuilder");
                    if (Modifier.isStatic(newBuilder.getModifiers())) {
                        return NONE;
                    }
                    return withBuilder(null, newBuilder, newBuilder.getReturnType());
                }
                if (named(type, "java.net.http.HttpRequest")) {
                    Class<?> httpRequest = Class.forName("java.net.http.HttpRequest", false,
                            type.getClassLoader());
                    // HttpRequest.newBuilder(HttpRequest, BiPredicate) requires JDK 16+;
                    // on older JDKs we fall back to NONE and record an injection failure.
                    Method copy = httpRequest.getMethod("newBuilder", httpRequest,
                            BiPredicate.class);
                    Class<?> builder = Class.forName("java.net.http.HttpRequest$Builder",
                            false, type.getClassLoader());
                    return withBuilder(copy, null, builder);
                }
            } catch (Throwable ignored) {
                // Unsupported library version or altered builder signature.
            }
            return NONE;
        }

        private static Copier withBuilder(Method copyBuilder, Method newBuilder,
                                          Class<?> builder) throws NoSuchMethodException {
            Method header = builder.getMethod("header", String.class, String.class);
            Method build = builder.getMethod("build");
            return new Copier(newBuilder, copyBuilder, header, build);
        }

        /** Returns {@code true} if {@code type} or any of its superclasses/superinterfaces has {@code name}. */
        private static boolean named(Class<?> type, String name) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                if (name.equals(c.getName())) {
                    return true;
                }
                for (Class<?> iface : c.getInterfaces()) {
                    if (name.equals(iface.getName())) {
                        return true;
                    }
                }
            }
            return false;
        }
    }
}
