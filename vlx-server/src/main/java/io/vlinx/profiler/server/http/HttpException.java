package io.vlinx.profiler.server.http;

/**
 * HTTP exception carrying a response status code. Request handlers throw this directly and the
 * top-level dispatcher converts it into a {@code {"error":"..."}} JSON response.
 *
 * <p>Validation errors such as invalid parameters or missing sessions can be thrown in place
 * without plumbing error return values up the call stack or accidentally turning into HTTP 500s.
 */
public final class HttpException extends RuntimeException {

    private final int status;

    public HttpException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }

    public static HttpException badRequest(String message) {
        return new HttpException(400, message);
    }

    public static HttpException notFound(String message) {
        return new HttpException(404, message);
    }
}
