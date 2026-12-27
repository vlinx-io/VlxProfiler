package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;

/**
 * Accessor chain for extracting a payload string step by step from an intercepted method argument
 * or receiver ({@code this}).
 *
 * <p>Built-in probes are written in Java and call framework getters directly (e.g. HTTP server
 * probe calling {@code getRequestURI()}). Declarative custom probes specify an accessor chain
 * instead, such as {@code arg1.getMethodName()} ("take argument 1, invoke {@code getMethodName()},
 * and use the returned string as the payload").
 *
 * <p>Supported forms are intentionally narrow:
 * <ul>
 *   <li>{@code arg0} - argument 0 itself (must be a {@link String} or boxed primitive)</li>
 *   <li>{@code arg0.getName()} - one zero-argument getter call</li>
 *   <li>{@code this.getJobName()} - getter call on the receiver</li>
 *   <li>{@code arg0.getFoo().getBar()} - up to {@link #MAX_LINKS} getter calls</li>
 * </ul>
 *
 * <p><b>Accessor methods must be pure reads.</b> The chain runs on the application thread's hot
 * path; invoking a method that mutates state, performs I/O, or acquires locks can degrade or break
 * production traffic. Payload resolution elapsed time is measured and reported separately in probe
 * statistics so overhead from custom chains remains visible.
 */
public final class PayloadChain {

    /** Chain root is a method parameter. */
    public static final int ROOT_ARG = 0;
    /** Chain root is the receiver ({@code this}). */
    public static final int ROOT_THIS = 1;

    /** Maximum number of getter calls permitted in a chain. */
    public static final int MAX_LINKS = 3;

    private final String source;
    private final int rootKind;
    private final int argIndex;
    private final String[] methods;
    /** Per-step reflective method cache keyed by concrete runtime class. */
    private final Link[] links;

    private PayloadChain(String source, int rootKind, int argIndex, String[] methods) {
        this.source = source;
        this.rootKind = rootKind;
        this.argIndex = argIndex;
        this.methods = methods;
        this.links = new Link[methods.length];
        for (int i = 0; i < methods.length; i++) {
            links[i] = new Link(methods[i], i == methods.length - 1);
        }
    }

    /**
     * Evaluates this chain starting from {@code root}.
     *
     * <p>The caller supplies {@code root} (pushed by instrumentation from the selected argument or
     * {@code this}). Returns {@code null} if any step yields {@code null} or fails; events are still
     * recorded without a payload and exceptions are never propagated onto the application stack.
     *
     * @param onBadMethod notified when a step's method is missing or has an incompatible return type
     */
    public String resolve(Object root, BadMethodListener onBadMethod) {
        Object current = root;
        for (int i = 0; i < links.length; i++) {
            if (current == null) {
                return null;
            }
            Method method = links[i].methodFor(current.getClass());
            if (method == PayloadAccessors.NONE) {
                if (onBadMethod != null) {
                    onBadMethod.onBadMethod(i, current.getClass());
                }
                return null;
            }
            try {
                current = method.invoke(current);
            } catch (Throwable t) {
                // Accessor runs target application code; swallow any exception so application
                // execution is unaffected and record the event without a payload.
                return null;
            }
        }
        return PayloadAccessors.stringify(current);
    }

    /** Callback notified when a link in the chain cannot resolve a valid accessor method. */
    public interface BadMethodListener {
        void onBadMethod(int linkIndex, Class<?> type);
    }

    /** One step in the chain: method name plus per-class cached lookup. */
    private static final class Link {
        private final String name;
        private final boolean last;
        private final ClassValue<Method> cache;

        Link(String name, boolean last) {
            this.name = name;
            this.last = last;
            this.cache = new ClassValue<Method>() {
                @Override
                protected Method computeValue(Class<?> type) {
                    return PayloadAccessors.find(type, Link.this.name, Link.this.last);
                }
            };
        }

        Method methodFor(Class<?> type) {
            return cache.get(type);
        }
    }

    /**
     * Parses a payload accessor chain expression.
     *
     * @throws IllegalArgumentException if the expression syntax is invalid
     */
    public static PayloadChain parse(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Payload chain is empty");
        }
        if (text.indexOf(' ') >= 0) {
            throw new IllegalArgumentException("Payload chain must not contain spaces: " + text);
        }

        String[] parts = split(text);
        String root = parts[0];
        int rootKind;
        int argIndex = -1;
        if ("this".equals(root)) {
            rootKind = ROOT_THIS;
        } else if (root.startsWith("arg")) {
            rootKind = ROOT_ARG;
            argIndex = parseArgIndex(root, text);
        } else {
            throw new IllegalArgumentException(
                    "Payload chain must start with 'this' or an argument such as 'arg0' or 'arg1', got '"
                            + root + "' (in '" + text + "')");
        }

        int links = parts.length - 1;
        if (links > MAX_LINKS) {
            throw new IllegalArgumentException("Payload chain allows at most " + MAX_LINKS
                    + " method calls, got " + links + ": " + text
                    + ". Deeper chains run more application code on the hot path");
        }
        if (links == 0 && rootKind == ROOT_THIS) {
            throw new IllegalArgumentException(
                    "Bare 'this' cannot produce a payload string: converting it would invoke toString(), "
                            + "executing arbitrary code on the hot path. Specify an explicit accessor such as 'this.getXxx()'");
        }

        String[] methods = new String[links];
        for (int i = 0; i < links; i++) {
            methods[i] = parseMethodName(parts[i + 1], text);
        }
        return new PayloadChain(text, rootKind, argIndex, methods);
    }

    /** Splits on '.' using a manual loop to avoid regex compilation. */
    private static String[] split(String text) {
        int count = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '.') {
                count++;
            }
        }
        String[] parts = new String[count];
        int start = 0;
        int index = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '.') {
                parts[index++] = text.substring(start, i);
                start = i + 1;
            }
        }
        parts[index] = text.substring(start);
        return parts;
    }

    private static int parseArgIndex(String root, String text) {
        String digits = root.substring(3);
        if (digits.isEmpty()) {
            throw new IllegalArgumentException(
                    "'arg' must be followed by a 0-based parameter index: " + text);
        }
        for (int i = 0; i < digits.length(); i++) {
            if (digits.charAt(i) < '0' || digits.charAt(i) > '9') {
                throw new IllegalArgumentException(
                        "'arg' index must contain digits only: " + text);
            }
        }
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Parameter index is too large: " + text);
        }
    }

    private static String parseMethodName(String part, String text) {
        if (!part.endsWith("()")) {
            if (part.endsWith(")")) {
                throw new IllegalArgumentException(
                        "Payload accessor method must take no arguments: " + part
                                + " (in '" + text + "')");
            }
            throw new IllegalArgumentException(
                    "Each step in a payload chain must be a method call like 'getXxx()'; "
                            + "direct field access is not supported: " + part + " (in '" + text + "')");
        }
        String name = part.substring(0, part.length() - 2);
        if (name.isEmpty() || !Character.isJavaIdentifierStart(name.charAt(0))) {
            throw new IllegalArgumentException(
                    "Invalid method name: " + part + " (in '" + text + "')");
        }
        for (int i = 1; i < name.length(); i++) {
            if (!Character.isJavaIdentifierPart(name.charAt(i))) {
                throw new IllegalArgumentException(
                        "Invalid method name: " + part + " (in '" + text + "')");
            }
        }
        return name;
    }

    /** Root kind ({@link #ROOT_ARG} or {@link #ROOT_THIS}). */
    public int rootKind() {
        return rootKind;
    }

    /** 0-based argument index when root is {@link #ROOT_ARG}, or -1 when root is {@link #ROOT_THIS}. */
    public int argIndex() {
        return argIndex;
    }

    /** Number of accessor calls in the chain (0 means the root argument itself is the String payload). */
    public int linkCount() {
        return methods.length;
    }

    /** Name of the accessor method at step {@code i}. */
    public String methodAt(int i) {
        return methods[i];
    }

    /** Original chain expression string for error reporting and logging. */
    public String source() {
        return source;
    }

    @Override
    public String toString() {
        return source;
    }
}
