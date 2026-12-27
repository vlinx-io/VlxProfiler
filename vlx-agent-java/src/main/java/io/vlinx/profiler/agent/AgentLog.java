package io.vlinx.profiler.agent;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Internal logger for the Java agent.
 *
 * <p>SLF4J and {@code java.util.logging} are intentionally avoided: the agent runs inside
 * a target process, and using the application's logging framework entangles the agent with
 * application class loading and configuration, risking misplaced output or class-loading
 * deadlocks before the logging framework is initialized. Writing directly to
 * {@code System.err} is safe and self-contained.
 */
public final class AgentLog {

    private static final DateTimeFormatter FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final int TRACE = 0;
    private static final int DEBUG = 1;
    private static final int INFO = 2;
    private static final int WARN = 3;
    private static final int ERROR = 4;
    private static final int OFF = 5;

    private static volatile int level = INFO;

    private AgentLog() {
    }

    public static void setLevel(String name) {
        switch (name == null ? "" : name.toLowerCase()) {
            case "trace": level = TRACE; break;
            case "debug": level = DEBUG; break;
            case "warn": level = WARN; break;
            case "error": level = ERROR; break;
            case "off": level = OFF; break;
            default: level = INFO; break;
        }
    }

    public static void trace(String message) { log(TRACE, "TRACE", message); }

    public static void debug(String message) { log(DEBUG, "DEBUG", message); }

    public static void info(String message) { log(INFO, "INFO ", message); }

    public static void warn(String message) { log(WARN, "WARN ", message); }

    public static void error(String message) { log(ERROR, "ERROR", message); }

    public static void error(String message, Throwable t) {
        log(ERROR, "ERROR", message);
        if (level <= ERROR) {
            t.printStackTrace(System.err);
        }
    }

    private static void log(int messageLevel, String tag, String message) {
        if (messageLevel < level) {
            return;
        }
        String line = LocalDateTime.now().format(FORMAT) + " [" + tag + "] [vlx] " + message
                + System.lineSeparator();
        // Encode directly to UTF-8 bytes rather than calling System.err.println.
        //
        // println encodes using stderr.encoding, which defaults to the system ANSI code page
        // on Windows (e.g., Cp1252 with console code page 437 on a Windows 10 x64 host).
        // Non-ASCII characters cannot be represented there and are irreversibly replaced
        // with question marks, breaking log assertions in verification scripts.
        //
        // Writing raw UTF-8 bytes keeps redirected log files valid on every platform.
        // We still write through System.err instead of opening a separate FileDescriptor.err
        // stream so that processes redirecting System.err continue to capture agent output;
        // PrintStream.write writes raw bytes without charset conversion.
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        System.err.write(bytes, 0, bytes.length);
        System.err.flush();
    }
}
