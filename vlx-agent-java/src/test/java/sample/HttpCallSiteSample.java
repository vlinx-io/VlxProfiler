package sample;

import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * Target fixture for call-site request replacement: invokes a real
 * {@code client.sendAsync(request, handler)} call site.
 *
 * <p>Because {@link HttpClient} is an abstract class with a {@code protected} constructor,
 * {@link Capturing} can subclass it directly and capture the outgoing {@link HttpRequest}.
 * Tests can then verify not just that bytecode rewriting happened, but that the rewritten
 * request reaches downstream intact with the original URI and method plus the injected trace header.
 *
 * <p>Asserting merely that bytecode changed is insufficient: replacing the wrong stack slot,
 * dropping the request body, or mismatching types would still pass a bytecode-diff check.
 */
public class HttpCallSiteSample {

    /** Target call site; typed as {@link HttpClient} so the invokevirtual owner is {@code java/net/http/HttpClient}. */
    public static Object call(HttpClient client, HttpRequest request,
                              HttpResponse.BodyHandler<String> handler) {
        return client.sendAsync(request, handler);
    }

    /** Minimal {@link HttpClient} stub that captures the request passed to {@code sendAsync}. */
    public static final class Capturing extends HttpClient {

        public HttpRequest captured;

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                                                               HttpResponse.BodyHandler<T> h) {
            captured = request;
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> h, HttpResponse.PushPromiseHandler<T> p) {
            return sendAsync(request, h);
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> h) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLParameters sslParameters() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }
}
