package io.vlinx.profiler.cli.control;

import io.vlinx.profiler.agent.trigger.MethodTriggerNative;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Tiny Java agent payload loaded into a target JVM by {@code vlx control}.
 *
 * <p>The CLI and the target JVM communicate through an agreed result file: the CLI passes the
 * command and result path in the agent argument string, and this agent writes its reply to that
 * file rather than polluting the target application's {@code stdout}.
 *
 * <p><b>{@link #agentmain} must never throw uncaught exceptions.</b> Throwing from
 * {@code agentmain} surfaces to the attach caller only as a generic agent initialization error
 * while dumping an unrelated stack trace into the application's logs. Every failure is written to
 * the result file instead so the CLI can report a clear message.
 *
 * <p>Depends solely on {@code java.base} and {@link MethodTriggerNative} so it can load cleanly
 * inside arbitrary target JVMs where {@code vlx-cli} is not on the classpath.
 */
public final class ControlAgent {

    private ControlAgent() {
    }

    public static void agentmain(String args, Instrumentation instrumentation) {
        StringBuilder out = new StringBuilder(256);
        String resultPath = valueOf(args, "result");
        try {
            run(args, out);
        } catch (Throwable t) {
            out.setLength(0);
            line(out, "status", "fail");
            line(out, "message", "Error executing control command in target process: " + t);
        }
        if (resultPath == null || resultPath.isEmpty()) {
            return;
        }
        try (OutputStream stream = Files.newOutputStream(Paths.get(resultPath))) {
            stream.write(out.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // If writing fails, the CLI side will time out waiting for the result file and report it.
        }
    }

    private static void run(String args, StringBuilder out) {
        int count = MethodTriggerNative.count();
        if (count <= 0) {
            line(out, "status", "fail");
            line(out, "message", MethodTriggerNative.isAvailable()
                    ? "The vlx agent is loaded in this process, but no externally controllable triggers are configured"
                    : "No vlx agent is loaded in this process");
            return;
        }

        String[] methods = new String[count];
        for (int i = 0; i < count; i++) {
            methods[i] = MethodTriggerNative.methodOf(i);
        }

        String op = valueOf(args, "op");
        if (!"fire".equals(op)) {
            line(out, "status", "ok");
            line(out, "count", Integer.toString(count));
            for (int i = 0; i < count; i++) {
                line(out, "trigger", i + " " + methods[i]);
            }
            return;
        }

        int index = pick(args, methods, out);
        if (index < 0) {
            return;
        }
        MethodTriggerNative.fire(index, describe(args));
        line(out, "status", "ok");
        line(out, "fired", index + " " + methods[index]);
    }

    /**
     * Resolves which trigger index to fire.
     *
     * <p>Name matching compares either the trailing method segment (e.g. {@code save} in
     * {@code vlx.control.save}) or the full qualified name, case-insensitively.
     */
    private static int pick(String args, String[] methods, StringBuilder out) {
        String wanted = valueOf(args, "index");
        if (wanted != null && !wanted.isEmpty()) {
            int index = Integer.parseInt(wanted);
            if (index < 0 || index >= methods.length) {
                line(out, "status", "fail");
                line(out, "message", "Trigger index " + index + " is out of range (total: "
                        + methods.length + ")");
                return -1;
            }
            return index;
        }

        String name = valueOf(args, "name");
        if (name == null || name.isEmpty()) {
            line(out, "status", "fail");
            line(out, "message", "No trigger specified");
            return -1;
        }
        int found = -1;
        int matches = 0;
        for (int i = 0; i < methods.length; i++) {
            if (matches(methods[i], name)) {
                matches++;
                found = i;
            }
        }
        if (matches == 1) {
            return found;
        }
        line(out, "status", "fail");
        if (matches == 0) {
            line(out, "message", "No trigger named " + name);
        } else {
            line(out, "message", matches + " triggers match " + name + "; disambiguate with --index");
        }
        line(out, "count", Integer.toString(methods.length));
        for (int i = 0; i < methods.length; i++) {
            line(out, "trigger", i + " " + methods[i]);
        }
        return -1;
    }

    private static boolean matches(String method, String name) {
        if (method == null) {
            return false;
        }
        if (method.equalsIgnoreCase(name)) {
            return true;
        }
        int dot = method.lastIndexOf('.');
        return dot >= 0 && method.substring(dot + 1).equalsIgnoreCase(name);
    }

    /** Formats a trigger source label recorded in the target JVM's log so operators recognize external commands. */
    private static String describe(String args) {
        String who = valueOf(args, "from");
        return who == null || who.isEmpty() ? "vlx control" : "vlx control (from " + who + ")";
    }

    /**
     * Extracts a {@code key=value} entry from semicolon-delimited agent arguments.
     *
     * <p>Semicolons are used instead of commas because file paths and method trigger names are
     * far less likely to contain semicolons.
     */
    private static String valueOf(String args, String key) {
        if (args == null) {
            return null;
        }
        String[] parts = args.split(";");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.startsWith(key + "=")) {
                return part.substring(key.length() + 1);
            }
        }
        return null;
    }

    private static void line(StringBuilder out, String tag, String text) {
        out.append(tag).append(' ').append(text).append('\n');
    }
}
