package io.vlinx.profiler.server;

import java.io.PrintStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Minimal built-in logger.
 *
 * <p>Uses the fixed format {@code yyyy-MM-dd HH:mm:ss [LEVEL] [system] message}, with the
 * level left-aligned and padded to 5 characters. Avoiding third-party logging dependencies
 * is a hard constraint in this project, and configuring {@code java.util.logging} with a
 * custom {@code Formatter} and {@code Handler} setup is more verbose than a single class.
 *
 * <p>Sequential {@code {}} placeholders in the message template are substituted with arguments.
 */
public final class Log {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** VLX_LOG_LEVEL takes precedence over the legacy VLX_DEBUG toggle. */
    private static volatile int minimumLevel = configuredLevel();
    private static final PrintStream FILE = configuredFile();

    private static int configuredLevel() {
        String value = System.getenv("VLX_LOG_LEVEL");
        if (value == null || value.isBlank())
            return Boolean.parseBoolean(System.getenv("VLX_DEBUG")) ? 0 : 1;
        switch (value.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "DEBUG": return 0;
            case "INFO": return 1;
            case "WARN": return 2;
            case "ERROR": return 3;
            case "OFF": return 4;
            default: throw new IllegalArgumentException("VLX_LOG_LEVEL must be DEBUG, INFO, WARN, ERROR, or OFF");
        }
    }

    private static PrintStream configuredFile() {
        String value = System.getenv("VLX_LOG_FILE");
        if (value == null || value.isBlank()) return null;
        try {
            java.nio.file.Path path = java.nio.file.Path.of(value).toAbsolutePath();
            java.nio.file.Files.createDirectories(path.getParent());
            return new PrintStream(java.nio.file.Files.newOutputStream(path,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND),
                    true, java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Failed to open log file specified by VLX_LOG_FILE", e);
        }
    }

    private static final ThreadLocal<String> REQUEST_ID = new ThreadLocal<>();

    public static RequestContext request(String supplied) {
        String id = supplied != null && supplied.matches("[A-Za-z0-9._-]{1,64}")
                ? supplied : java.util.UUID.randomUUID().toString();
        return new RequestContext(id);
    }

    public static String requestId() {
        String id = REQUEST_ID.get();
        return id == null ? "system" : id;
    }

    public static final class RequestContext implements AutoCloseable {
        private final String previous = REQUEST_ID.get();
        private RequestContext(String id) { REQUEST_ID.set(id); }
        @Override public void close() {
            if (previous == null) REQUEST_ID.remove(); else REQUEST_ID.set(previous);
        }
    }

    private Log() {
    }

    public static void setDebugEnabled(boolean enabled) {
        minimumLevel = enabled ? 0 : Math.max(1, minimumLevel);
    }

    public static boolean isDebugEnabled() {
        return minimumLevel == 0;
    }

    public static void debug(String message, Object... args) {
        if (isDebugEnabled()) {
            print(System.out, "DEBUG", format(message, args), null);
        }
    }

    public static void info(String message, Object... args) {
        print(System.out, "INFO", format(message, args), null);
    }

    public static void warn(String message, Object... args) {
        print(System.out, "WARN", format(message, args), null);
    }

    public static void error(String message, Object... args) {
        print(System.err, "ERROR", format(message, args), null);
    }

    public static void error(Throwable cause, String message, Object... args) {
        print(System.err, "ERROR", format(message, args), cause);
    }

    public static void error(String message, Throwable cause) {
        print(System.err, "ERROR", message, cause);
    }

    private static void print(PrintStream out, String level, String message, Throwable cause) {
        int severity = "DEBUG".equals(level) ? 0 : "INFO".equals(level) ? 1 : "WARN".equals(level) ? 2 : 3;
        if (severity < minimumLevel) return;
        StringBuilder sb = new StringBuilder(96);
        sb.append(LocalDateTime.now().format(TIME));
        sb.append(" [").append(pad(level)).append("] [").append(requestId()).append("] ")
                .append(message.replace('\n', ' ').replace('\r', ' '));
        synchronized (Log.class) {
            out.println(sb);
            if (cause != null) {
                cause.printStackTrace(out);
            }
            out.flush();
            if (FILE != null) {
                FILE.println(sb);
                if (cause != null) cause.printStackTrace(FILE);
                FILE.flush();
            }
        }
    }

    private static String pad(String level) {
        return level.length() >= 5 ? level : level + " ".repeat(5 - level.length());
    }

    /** Substitutes {} placeholders sequentially; excess placeholders are left unchanged. */
    static String format(String template, Object... args) {
        if (args == null || args.length == 0) {
            return template;
        }
        StringBuilder sb = new StringBuilder(template.length() + 32);
        int argIndex = 0;
        int i = 0;
        while (i < template.length()) {
            int hole = template.indexOf("{}", i);
            if (hole < 0 || argIndex >= args.length) {
                sb.append(template, i, template.length());
                break;
            }
            sb.append(template, i, hole).append(args[argIndex++]);
            i = hole + 2;
        }
        return sb.toString();
    }
}
