package io.vlinx.profiler.cli;

/** Exposes package-private helpers on {@code AttachCommand} to tests in other packages. */
public final class AttachCommandTestAccess {

    private AttachCommandTestAccess() {
    }

    public static long parseDurationSeconds(String text) {
        return AttachCommand.parseDurationSeconds(text);
    }

    public static int portOf(String server) {
        return AttachCommand.portOf(server);
    }
}
