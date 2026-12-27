package io.vlinx.profiler.cli.remote;

/**
 * Exposes two package-private {@code AttachCommand} helpers to tests in this package
 * without widening production API visibility.
 */
final class AttachCommandAccess {

    private AttachCommandAccess() {
    }

    static long parseDurationSeconds(String text) {
        return io.vlinx.profiler.cli.AttachCommandTestAccess.parseDurationSeconds(text);
    }

    static int portOf(String server) {
        return io.vlinx.profiler.cli.AttachCommandTestAccess.portOf(server);
    }
}
