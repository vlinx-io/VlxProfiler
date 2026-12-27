package io.vlinx.profiler.agent.trace;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link TraceInjectSites}: <b>match every supported HTTP call site and never touch
 * unrelated methods</b>.
 *
 * <p>Because call-site rewriting replaces an argument on the operand stack, matching a wrong
 * method would pass a copied object into arbitrary user logic.
 */
class TraceInjectSitesTest {

    @Test
    void matchesOkHttpNewCallSites() {
        assertNotNull(TraceInjectSites.match("okhttp3/OkHttpClient", "newCall",
                "(Lokhttp3/Request;)Lokhttp3/Call;"));
        // When typed as Call.Factory, the invokeinterface owner in bytecode is okhttp3/Call$Factory.
        assertNotNull(TraceInjectSites.match("okhttp3/Call$Factory", "newCall",
                "(Lokhttp3/Request;)Lokhttp3/Call;"));
    }

    @Test
    void matchesJdkHttpClientSendAndSendAsyncOverloads() {
        assertNotNull(TraceInjectSites.match("java/net/http/HttpClient", "send",
                "(Ljava/net/http/HttpRequest;Ljava/net/http/HttpResponse$BodyHandler;)"
                        + "Ljava/net/http/HttpResponse;"));
        assertNotNull(TraceInjectSites.match("java/net/http/HttpClient", "sendAsync",
                "(Ljava/net/http/HttpRequest;Ljava/net/http/HttpResponse$BodyHandler;)"
                        + "Ljava/util/concurrent/CompletableFuture;"));
        assertNotNull(TraceInjectSites.match("java/net/http/HttpClient", "sendAsync",
                "(Ljava/net/http/HttpRequest;Ljava/net/http/HttpResponse$BodyHandler;"
                        + "Ljava/net/http/HttpResponse$PushPromiseHandler;)"
                        + "Ljava/util/concurrent/CompletableFuture;"));
    }

    @Test
    void rewritesFirstArgumentAtMatchedSites() {
        assertEquals(0, TraceInjectSites.match("java/net/http/HttpClient", "send",
                "(Ljava/net/http/HttpRequest;Ljava/net/http/HttpResponse$BodyHandler;)"
                        + "Ljava/net/http/HttpResponse;").argIndex);
    }

    @Test
    void ignoresApplicationMethodsWithSameSignature() {
        // User-defined helper methods sharing the same name and descriptor must not be rewritten.
        assertNull(TraceInjectSites.match("com/acme/MyGateway", "send",
                "(Ljava/net/http/HttpRequest;Ljava/net/http/HttpResponse$BodyHandler;)"
                        + "Ljava/net/http/HttpResponse;"));
        assertNull(TraceInjectSites.match("com/acme/MyClient", "newCall",
                "(Lokhttp3/Request;)Lokhttp3/Call;"));
    }

    @Test
    void excludesClientsWithMutableRequestObjects() {
        // Apache and Spring HTTP clients have mutable requests handled directly by HttpClientProbe.
        assertNull(TraceInjectSites.match("org/apache/hc/client5/http/impl/classic/X",
                "execute", "(Lorg/apache/hc/core5/http/ClassicHttpRequest;)"
                        + "Lorg/apache/hc/core5/http/ClassicHttpResponse;"));
    }

    @Test
    void coarseFilterMatchesOnlyBytecodeReferencingSupportedRequestTypes() {
        assertTrue(TraceInjectSites.mayContainSite(bytes("okhttp3/Request")));
        assertTrue(TraceInjectSites.mayContainSite(bytes("java/net/http/HttpRequest")));
        assertFalse(TraceInjectSites.mayContainSite(bytes("java/util/ArrayList")),
                "Overly broad pre-filtering would force unnecessary ASM parsing on every class");
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
