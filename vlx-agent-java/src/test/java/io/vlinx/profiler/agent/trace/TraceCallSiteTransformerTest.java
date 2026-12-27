package io.vlinx.profiler.agent.trace;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end bytecode rewrite tests for replacing immutable HTTP request arguments at call sites
 * with copies carrying {@code traceparent}.
 *
 * <p>Rewrites, loads, and invokes the sample class to verify three invariants together:
 * <b>the {@code traceparent} header is injected</b>, <b>existing URI, method, headers, and
 * timeout are preserved</b>, and <b>unrelated classes remain untouched</b>.
 *
 * <p>Tests {@code java.net.http} directly; OkHttp uses the same rewrite pipeline and its call-site
 * matching rules are covered in {@link TraceInjectSitesTest}.
 */
class TraceCallSiteTransformerTest {

    private static final String SAMPLE = "sample.HttpCallSiteSample";
    private static final String SAMPLE_INTERNAL = "sample/HttpCallSiteSample";

    private static final String INBOUND =
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @BeforeEach
    void setUp() {
        TraceContext.setEnabled(true);
        TraceContext.reset();
        TraceContext.setSink((hi, lo, span, parent, flags, kind, nameIdx, nanos, wait) -> { });
        TraceInject.reset();
    }

    @AfterEach
    void tearDown() {
        TraceContext.setSink(null);
        TraceContext.setEnabled(false);
        TraceContext.reset();
        TraceInject.reset();
    }

    @Test
    void rewrittenCallDeliversRequestWithTraceparentAndPreservesFields() throws Exception {
        assertTrue(TraceContext.enterServer(INBOUND, 1));
        HttpRequest original = HttpRequest.newBuilder(URI.create("http://127.0.0.1:19999/orders"))
                .header("x-biz", "keep-me")
                .timeout(java.time.Duration.ofSeconds(7))
                .build();

        HttpRequest delivered = call(original);

        assertNotSame(original, delivered, "Immutable request must be replaced with a new copy");
        assertEquals(TraceContext.currentTraceparent(),
                delivered.headers().firstValue("traceparent").orElse(null),
                "Copied request must carry the current span's traceparent header");
        assertEquals("keep-me", delivered.headers().firstValue("x-biz").orElse(null),
                "Existing request headers must be preserved");
        assertEquals(original.uri(), delivered.uri(), "Request URI must be preserved");
        assertEquals(original.method(), delivered.method(), "Request method must be preserved");
        assertEquals(original.timeout(), delivered.timeout(), "Request timeout must be preserved");
        assertEquals(1, TraceInject.copiedCount());
        assertEquals(0, TraceInject.failedCount());
        TraceContext.exit();
    }

    @Test
    void passesOriginalRequestThroughWhenNoActiveSpan() throws Exception {
        HttpRequest original = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:19999/orders")).build();

        HttpRequest delivered = call(original);

        assertSame(original, delivered,
                "When no span is active on the thread, the original request should be passed unchanged");
        assertEquals(0, TraceInject.copiedCount());
        assertEquals(0, TraceInject.failedCount(),
                "Absence of an active span is not an injection failure");
    }

    @Test
    void passesOriginalRequestThroughWhenTracingDisabled() throws Exception {
        TraceContext.setEnabled(false);
        HttpRequest original = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:19999/orders")).build();

        assertSame(original, call(original));
        assertEquals(0, TraceInject.copiedCount());
    }

    @Test
    void rewritesSingleMatchingCallSiteInSampleClass() throws Exception {
        TraceCallSiteTransformer transformer = new TraceCallSiteTransformer();
        byte[] rewritten = transformer.transform(getClass().getClassLoader(), SAMPLE_INTERNAL,
                null, null, readBytes());
        assertNotNull(rewritten, "Sample class contains sendAsync and must be rewritten");
        assertEquals(1, transformer.rewrittenSites());
        assertEquals(1, transformer.transformedClasses());
    }

    @Test
    void leavesUnrelatedClassesUntouched() throws Exception {
        TraceCallSiteTransformer transformer = new TraceCallSiteTransformer();
        byte[] original = readBytes("java/util/ArrayList");
        assertEquals(null, transformer.transform(getClass().getClassLoader(),
                "java/util/ArrayList", null, null, original));
        assertEquals(0, transformer.rewrittenSites());
    }

    // ---------------- Sample target loading ----------------

    /** Invokes the rewritten sample class once and returns the {@link HttpRequest} seen downstream. */
    private HttpRequest call(HttpRequest request) throws Exception {
        Class<?> type = instrumented();
        Class<?> capturing = Class.forName(SAMPLE + "$Capturing", true, type.getClassLoader());
        Object client = capturing.getDeclaredConstructor().newInstance();
        HttpResponse.BodyHandler<String> handler = HttpResponse.BodyHandlers.ofString();
        type.getMethod("call", java.net.http.HttpClient.class, HttpRequest.class,
                        HttpResponse.BodyHandler.class)
                .invoke(null, client, request, handler);
        return (HttpRequest) capturing.getField("captured").get(client);
    }

    private Class<?> instrumented() throws Exception {
        byte[] rewritten = new TraceCallSiteTransformer().transform(
                getClass().getClassLoader(), SAMPLE_INTERNAL, null, null, readBytes());
        assertNotNull(rewritten, "Sample class was not rewritten");
        // Override loadClass to be child-first for SAMPLE and its inner classes so parent
        // delegation does not return the uninstrumented test-classpath version.
        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve)
                    throws ClassNotFoundException {
                if (name.startsWith(SAMPLE)) {
                    Class<?> already = findLoadedClass(name);
                    if (already == null) {
                        byte[] body = name.equals(SAMPLE) ? rewritten
                                : readQuietly(name.replace('.', '/'));
                        already = defineClass(name, body, 0, body.length);
                    }
                    if (resolve) {
                        resolveClass(already);
                    }
                    return already;
                }
                return super.loadClass(name, resolve);
            }
        };
        Class<?> loaded = Class.forName(SAMPLE, true, loader);
        assertSame(loader, loaded.getClassLoader(),
                "Loaded class did not come from the child instrumentation class loader");
        return loaded;
    }

    private static byte[] readQuietly(String internalName) {
        try {
            return readBytes(internalName);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] readBytes() throws IOException {
        return readBytes(SAMPLE_INTERNAL);
    }

    private static byte[] readBytes(String internalName) throws IOException {
        try (InputStream in = TraceCallSiteTransformerTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(in, "Missing bytecode resource for " + internalName);
            return in.readAllBytes();
        }
    }
}
