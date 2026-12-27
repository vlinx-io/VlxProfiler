package io.vlinx.profiler.cli.remote;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Executes a local command and captures both output streams.
 *
 * <p>All three remote transports invoke local {@code ssh}, {@code docker}, or {@code kubectl}
 * subprocesses underneath, so subprocess execution lives in one place.
 *
 * <p><b>Both streams must be drained concurrently.</b> Reading stdout first and waiting for the
 * process to exit before reading stderr deadlocks once stderr fills the OS pipe buffer (typically
 * 64 KB): the child blocks waiting for stderr to be drained while the parent blocks waiting for
 * the child to exit. A single verbose {@code kubectl} error is enough to fill that buffer.
 */
public final class ProcessRunner {

    private ProcessRunner() {
    }

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");

    /**
     * Builds a {@link ProcessBuilder} for a local command. All transports must use this helper
     * rather than instantiating {@code ProcessBuilder} directly.
     *
     * <p>On Windows, when Java assembles arguments into a single command line string, it wraps
     * space-containing arguments in outer quotes <b>without escaping embedded double quotes</b>.
     * As a result, a container command like {@code sh -c 'cat > "$tmp" && mv -- "$tmp" "$2"'}
     * arrives stripped of its inner quotes, splitting space-containing paths into separate words
     * (for example, failing with {@code mv: target '0' is not a directory}). On Windows we
     * pre-quote every argument according to {@code CommandLineToArgvW} rules; Java sees an
     * already-quoted argument and passes it through verbatim.
     */
    public static ProcessBuilder builder(List<String> command) {
        if (!WINDOWS || command.isEmpty()) {
            return new ProcessBuilder(command);
        }
        List<String> quoted = new ArrayList<>(command.size());
        quoted.add(command.get(0));
        for (String argument : command.subList(1, command.size())) {
            quoted.add(windowsQuote(argument));
        }
        return new ProcessBuilder(quoted);
    }

    /** Quotes an argument for {@code CommandLineToArgvW}: wrap in double quotes, double backslashes before a quote plus one escape backslash, and double trailing backslashes. */
    static String windowsQuote(String argument) {
        StringBuilder out = new StringBuilder(argument.length() + 2).append('"');
        int backslashes = 0;
        for (int i = 0; i < argument.length(); i++) {
            char c = argument.charAt(i);
            if (c == '\\') {
                backslashes++;
                continue;
            }
            out.append("\\".repeat(c == '"' ? backslashes * 2 + 1 : backslashes)).append(c);
            backslashes = 0;
        }
        return out.append("\\".repeat(backslashes * 2)).append('"').toString();
    }

    /** Runs a command to completion, forcibly terminating it and throwing on timeout. */
    public static RemoteTransport.Result run(List<String> command, long timeoutSeconds)
            throws IOException, InterruptedException {
        ProcessBuilder builder = builder(command);
        Process process = builder.start();
        process.getOutputStream().close();     // Close stdin immediately so the child cannot block waiting for input

        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        Thread outReader = drain(process.getInputStream(), out);
        Thread errReader = drain(process.getErrorStream(), err);

        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            outReader.join(1000);
            errReader.join(1000);
            throw new IOException("Command " + command.get(0) + " timed out after "
                    + timeoutSeconds + "s and was forcibly terminated");
        }
        outReader.join(5000);
        errReader.join(5000);
        return new RemoteTransport.Result(process.exitValue(), out.toString(), err.toString());
    }

    /** Starts a long-lived background command without waiting for exit (used for port-forwarding tunnels). */
    public static Process start(List<String> command) throws IOException {
        ProcessBuilder builder = builder(command);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        process.getOutputStream().close();
        // Drain combined output continuously so the subprocess never blocks on a full pipe buffer.
        // Port-forwarding commands produce no output during normal operation; connectivity checks detect failures.
        drain(process.getInputStream(), new StringBuilder());
        return process;
    }

    private static Thread drain(InputStream in, StringBuilder into) {
        Thread thread = new Thread(() -> {
            try (InputStream stream = in) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = stream.read(buffer)) > 0) {
                    synchronized (into) {
                        into.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
                    }
                }
            } catch (IOException ignored) {
                // Stream reads may fail when the process is killed; remaining output is no longer needed.
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** Checks whether a CLI binary is available locally before emitting an opaque launch error. */
    public static boolean available(String command) {
        try {
            return run(List.of(command, "--version"), 10).exitCode >= 0;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }
}
