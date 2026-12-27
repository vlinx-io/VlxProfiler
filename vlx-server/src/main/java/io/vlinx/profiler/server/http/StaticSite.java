package io.vlinx.profiler.server.http;

import io.vlinx.profiler.server.Log;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Serves static frontend build assets and falls back to {@code index.html} exclusively for SPA page routes.
 *
 * <p>SPA fallback prevents 404s when reloading client-side routes: the browser requests paths such
 * as {@code /s/s1/cpu/tree} directly from the server, where no corresponding physical file exists.
 * Returning {@code index.html} lets the frontend boot and render the route from the URL.
 *
 * <p>For security, every resolved path is normalized and verified to remain strictly under the site
 * root directory, blocking path traversal attempts such as {@code /../../etc/passwd}.
 */
public final class StaticSite {

    private final Path root;
    private final Path indexFile;

    private StaticSite(Path root) {
        this.root = root;
        this.indexFile = root.resolve("index.html");
    }

    /** Returns {@code null} if {@code dist} is missing or lacks {@code index.html}, signaling API-only mode. */
    public static StaticSite openIfPresent(Path dist) {
        if (dist == null) {
            return null;
        }
        Path root = dist.toAbsolutePath().normalize();
        if (!Files.isDirectory(root) || !Files.isRegularFile(root.resolve("index.html"))) {
            return null;
        }
        try {
            return new StaticSite(root.toRealPath());
        } catch (IOException e) {
            return null;
        }
    }

    public Path root() {
        return root;
    }

    public HttpResponse serve(String urlPath) throws IOException {
        Path file = resolve(urlPath);
        if (file == null) {
            return HttpResponse.error(404, "Static resource not found");
        }
        if (Files.isRegularFile(file)) {
            return fileResponse(file);
        }
        return isPagePath(urlPath) ? fileResponse(indexFile)
                : HttpResponse.error(404, "Static resource not found");
    }

    /** Separates SPA page routes from static assets so missing scripts, downloads, and docs never return HTML. */
    private static boolean isPagePath(String path) {
        if (path == null || path.isEmpty() || path.equals("/")) {
            return true;
        }
        String last = path.substring(path.lastIndexOf('/') + 1);
        if (last.contains(".")) {
            return false;
        }
        return path.equals("/perf") || path.equals("/perf/")
                || path.startsWith("/s/")
                || path.equals("/compare") || path.startsWith("/compare/");
    }

    private Path resolve(String urlPath) {
        if (urlPath == null || urlPath.isEmpty() || urlPath.equals("/")) {
            return indexFile;
        }
        String relative = urlPath.startsWith("/") ? urlPath.substring(1) : urlPath;
        if (relative.indexOf('\\') >= 0 || relative.indexOf('\0') >= 0) {
            return null;
        }
        for (String segment : relative.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                return null;
            }
        }
        Path candidate = root.resolve(relative).normalize();
        if (!candidate.startsWith(root)) {
            Log.warn("Blocked out-of-bounds static resource request: {}", urlPath);
            return null;
        }
        if (Files.isDirectory(candidate)) {
            return candidate.resolve("index.html");
        }
        return candidate;
    }

    private HttpResponse fileResponse(Path file) throws IOException {
        Path realFile = file.toRealPath();
        if (!realFile.startsWith(root)) {
            return HttpResponse.error(404, "Static resource not found");
        }
        byte[] bytes = Files.readAllBytes(realFile);
        HttpResponse response = new HttpResponse(200, contentType(file.getFileName().toString()), bytes);
        String name = file.getFileName().toString();
        if (name.equals("index.html")) {
            // Do not cache the SPA entry point so users pick up new frontend builds immediately.
            response.header("Cache-Control", "no-cache");
        } else {
            response.header("Cache-Control", "public, max-age=3600");
        }
        return response;
    }

    static String contentType(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String ext = dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase();
        return switch (ext) {
            case "html", "htm" -> "text/html; charset=utf-8";
            case "js", "mjs" -> "text/javascript; charset=utf-8";
            case "css" -> "text/css; charset=utf-8";
            case "json" -> "application/json; charset=utf-8";
            case "svg" -> "image/svg+xml";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "ico" -> "image/x-icon";
            case "woff" -> "font/woff";
            case "woff2" -> "font/woff2";
            case "ttf" -> "font/ttf";
            case "map" -> "application/json; charset=utf-8";
            case "txt" -> "text/plain; charset=utf-8";
            case "wasm" -> "application/wasm";
            default -> "application/octet-stream";
        };
    }
}
