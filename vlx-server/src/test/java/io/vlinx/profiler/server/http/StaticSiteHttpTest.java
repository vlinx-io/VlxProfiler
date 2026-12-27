package io.vlinx.profiler.server.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticSiteHttpTest {
    // Checked against project port allocations and local listeners; override via system property on conflict.
    private static final int TEST_PORT = Integer.getInteger("vlx.static.test.port", 21128);
    private static final String INDEX = "<!doctype html><title>vlx</title>";

    @TempDir Path directory;

    private StaticSite site() throws Exception {
        Files.writeString(directory.resolve("index.html"), INDEX);
        Files.createDirectories(directory.resolve("assets"));
        Files.writeString(directory.resolve("assets/app.js"), "export const ready = true;");
        return StaticSite.openIfPresent(directory);
    }

    @Test void existingAndNewDeepPageRoutesReturnUncachedIndex() throws Exception {
        StaticSite site = site();
        for (String path : new String[]{"/", "/perf", "/compare/hotspots", "/s/s1/cpu/tree",
                "/s/s1/cpu/call-tracer", "/s/s1/cpu/complexity/methods/new"}) {
            var response = site.serve(path);
            assertEquals(200, response.status(), path);
            assertEquals(INDEX, new String(response.body(), java.nio.charset.StandardCharsets.UTF_8), path);
            assertEquals("no-cache", response.headers().get("Cache-Control"), path);
        }
    }

    @Test void missingAssetsDownloadsAndDocsDoNotFallBackToPage() throws Exception {
        StaticSite site = site();
        for (String path : new String[]{"/assets/missing.js", "/assets/missing", "/docs/manual",
                "/downloads/snapshot", "/download", "/s/s1/snapshot.vlxsnap", "/unknown"}) {
            var response = site.serve(path);
            assertEquals(404, response.status(), path);
            assertFalse(new String(response.body()).contains(INDEX), path);
        }
    }

    @Test void realAssetsPreserveContentTypeAndCachePolicy() throws Exception {
        var response = site().serve("/assets/app.js");
        assertEquals(200, response.status());
        assertEquals("text/javascript; charset=utf-8", response.headers().get("Content-Type"));
        assertEquals("public, max-age=3600", response.headers().get("Cache-Control"));
    }

    @Test void outOfBoundsAndTraversalPathsDoNotFallBack() throws Exception {
        StaticSite site = site();
        for (String path : new String[]{"/../../outside", "/s/s1/../../docs/manual", "/s/./s1",
                "/s/s1/..\\..\\outside", "/s/s1/\0bad"}) {
            assertEquals(404, site.serve(path).status(), path);
        }
    }

    @Test void httpDeepFallbackPreservesApiErrorsAllowedMethodsAndRequestId() throws Exception {
        Router router = new Router().post("/api/command", request ->
                io.vlinx.profiler.server.http.HttpResponse.json(200,
                        "{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        try (HttpServer server = new HttpServer("127.0.0.1", TEST_PORT, router, site(), null)) {
            server.start();
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            for (String path : new String[]{"/s/s1/cpu/call-tracer?thread=3&offset=10",
                    "/s/s1/cpu/complexity/methods/new?model=linear"}) {
                var response = send(client, path, "GET");
                assertEquals(200, response.statusCode());
                assertEquals(INDEX, response.body());
                assertEquals("static-check", response.headers().firstValue("X-Request-Id").orElseThrow());
            }
            for (String path : new String[]{"/api", "/api/missing", "/ws/missing", "/assets/missing.js",
                    "/docs/manual", "/downloads/snapshot", "/s/s1/%2e%2e/%2e%2e/secret"}) {
                assertEquals(404, send(client, path, "GET").statusCode(), path);
            }
            for (String method : new String[]{"POST", "DELETE", "PUT"}) {
                var response = send(client, "/s/s1/cpu/call-tracer", method);
                assertEquals(405, response.statusCode(), method);
                assertEquals("GET", response.headers().firstValue("Allow").orElseThrow());
            }
            assertEquals(200, send(client, "/api/command", "POST").statusCode());
            assertEquals(405, send(client, "/api/command", "GET").statusCode());
            assertTrue(send(client, "/assets/app.js", "GET").body().contains("ready"));
        }
    }

    private HttpResponse<String> send(HttpClient client, String path, String method) throws Exception {
        assertTrue(TEST_PORT >= 10000 && TEST_PORT <= 49151);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + TEST_PORT + path))
                .timeout(Duration.ofSeconds(5)).header("X-Request-Id", "static-check")
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertNotNull(response.body());
        return response;
    }
}
