package io.vlinx.profiler.agent.trace;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Registry of outbound HTTP client call sites whose immutable request argument must be copied
 * by {@link TraceInject}.
 *
 * <p>Call patterns outside this explicit table are never rewritten. Each entry is hardcoded so
 * parameter replacement safety is verified explicitly.
 *
 * <h2>Why only OkHttp and {@code java.net.http}</h2>
 *
 * <p>Apache HttpClient and Spring HTTP clients use mutable request objects, allowing the HTTP
 * client probe to set headers directly on method entry without replacing the request object.
 * OkHttp's {@code Request} and {@code java.net.http.HttpRequest} are immutable and require
 * call-site replacement.
 *
 * <h2>Matching by method name + descriptor with package-prefix owner check</h2>
 *
 * <p>Call instructions record the static receiver type at the call site: an OkHttp client
 * referenced as {@code OkHttpClient} versus {@code Call.Factory} emits different owner types in
 * bytecode. Matching the fixed method name and descriptor while restricting the owner package
 * prefix covers all receiver supertypes/subtypes without touching unrelated application methods
 * that happen to be named {@code send} or {@code newCall}.
 */
final class TraceInjectSites {

    /** Rewrite specification identifying which 0-based argument index to replace. */
    static final class Site {
        final int argIndex;

        Site(int argIndex) {
            this.argIndex = argIndex;
        }
    }

    private static final Site FIRST_ARG = new Site(0);

    private static final Set<String> SITES = build();

    private TraceInjectSites() {
    }

    private static Set<String> build() {
        Set<String> m = new LinkedHashSet<>();

        // ---- OkHttp ----
        // Request is sealed into the returned Call at newCall(...) time.
        m.add("newCall(Lokhttp3/Request;)Lokhttp3/Call;");

        // ---- java.net.http ----
        // One synchronous send and two asynchronous sendAsync overloads.
        m.add("send(Ljava/net/http/HttpRequest;Ljava/net/http/HttpResponse$BodyHandler;)"
                + "Ljava/net/http/HttpResponse;");
        m.add("sendAsync(Ljava/net/http/HttpRequest;Ljava/net/http/HttpResponse$BodyHandler;)"
                + "Ljava/util/concurrent/CompletableFuture;");
        m.add("sendAsync(Ljava/net/http/HttpRequest;Ljava/net/http/HttpResponse$BodyHandler;"
                + "Ljava/net/http/HttpResponse$PushPromiseHandler;)"
                + "Ljava/util/concurrent/CompletableFuture;");

        return m;
    }

    /**
     * Checks whether an invocation matches a supported immutable-request send site.
     *
     * @return matching {@link Site} descriptor, or {@code null} if not a target call site
     */
    static Site match(String owner, String name, String descriptor) {
        if (!isKnownOwner(owner)) {
            return null;
        }
        return SITES.contains(name + descriptor) ? FIRST_ARG : null;
    }

    private static boolean isKnownOwner(String owner) {
        return owner.startsWith("okhttp3/") || owner.startsWith("java/net/http/");
    }

    /**
     * Fast raw-byte pre-check before parsing a class file with ASM.
     *
     * <p>A class cannot invoke any of the target call sites unless its constant pool contains
     * {@code okhttp3/Request} or {@code java/net/http/HttpRequest}.
     */
    static boolean mayContainSite(byte[] classfile) {
        return contains(classfile, "okhttp3/Request")
                || contains(classfile, "java/net/http/HttpRequest");
    }

    private static boolean contains(byte[] haystack, String needle) {
        int n = needle.length();
        int limit = haystack.length - n;
        outer:
        for (int i = 0; i <= limit; i++) {
            for (int j = 0; j < n; j++) {
                if (haystack[i + j] != (byte) needle.charAt(j)) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
