package io.vlinx.profiler.agent.probe;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Parses custom probe definitions into {@link ProbeDefinition} instances.
 *
 * <p>Supports two input formats: a minimal YAML configuration file and a compact inline CLI option.
 * Both formats funnel into the same validation logic so accepted patterns and error rules never
 * diverge between file-based and command-line configurations.
 *
 * <p>Example YAML file:
 * <pre>
 * probes:
 *   - name: dubbo
 *     displayName: Dubbo
 *     classes: "org.apache.dubbo.rpc.filter.**"
 *     methods:
 *       - method: invoke
 *         payload: arg1.getMethodName()
 * </pre>
 *
 * <p>Uses a small zero-dependency YAML subset parser rather than bundling a third-party YAML
 * library into the agent JAR, avoiding classpath version conflicts inside target applications.
 */
public final class ProbeDefinitionParser {

    private ProbeDefinitionParser() {
    }

    /** Reads and parses a YAML probe definition file, throwing {@link ProbeDefinitionException} on error. */
    public static List<ProbeDefinition> parseFile(String path) {
        Path file = Paths.get(path);
        if (!Files.isReadable(file)) {
            throw new ProbeDefinitionException(path, "File does not exist or is not readable");
        }
        String text;
        try {
            text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ProbeDefinitionException(path, "Failed to read file: " + e);
        }
        return parseYaml(text, file.getFileName().toString());
    }

    // ---------------- YAML file format ----------------

    /**
     * @param fileName file label used in line-accurate error messages
     */
    public static List<ProbeDefinition> parseYaml(String text, String fileName) {
        List<Line> lines = tokenize(text);
        if (lines.isEmpty()) {
            throw new ProbeDefinitionException(fileName, "File is empty; no probes defined");
        }
        Cursor cursor = new Cursor(lines, fileName);

        Line first = cursor.peek();
        if (first == null || !"probes".equals(keyOf(first))) {
            throw new ProbeDefinitionException(cursor.where(first),
                    "File must start with 'probes:' followed by probe entries");
        }
        cursor.next();

        List<ProbeDefinition> definitions = new ArrayList<>();
        Line item = cursor.peek();
        if (item == null || !item.content.startsWith("- ")) {
            throw new ProbeDefinitionException(cursor.where(item),
                    "Entries under 'probes:' must start with '- '");
        }
        int indent = item.indent;
        while (cursor.peek() != null && cursor.peek().indent == indent
                && cursor.peek().content.startsWith("- ")) {
            definitions.add(parseOneProbe(cursor));
        }
        Line leftover = cursor.peek();
        if (leftover != null) {
            throw new ProbeDefinitionException(cursor.where(leftover),
                    "Unexpected indentation after previous probe entry ended: " + leftover.content);
        }
        if (definitions.isEmpty()) {
            throw new ProbeDefinitionException(fileName, "No probes defined");
        }
        return definitions;
    }

    private static ProbeDefinition parseOneProbe(Cursor cursor) {
        Line head = cursor.next();
        int bodyIndent = head.indent + dashWidth(head.content);
        ProbeDefinition.Builder builder = new ProbeDefinition.Builder();
        builder.origin = cursor.where(head);

        // The text after the leading "- " is itself the first key-value pair of the probe entry.
        Line firstKey = new Line(head.line, bodyIndent, head.content.substring(
                dashWidth(head.content)));
        readProbeKey(cursor, builder, firstKey);

        while (cursor.peek() != null && cursor.peek().indent == bodyIndent) {
            readProbeKey(cursor, builder, cursor.next());
        }
        Line deeper = cursor.peek();
        if (deeper != null && deeper.indent > bodyIndent) {
            throw new ProbeDefinitionException(cursor.where(deeper),
                    "Unexpected deeper indentation after a scalar key: " + deeper.content);
        }
        return builder.build();
    }

    private static void readProbeKey(Cursor cursor, ProbeDefinition.Builder builder, Line line) {
        String key = keyOf(line);
        String value = valueOf(line);
        String where = cursor.where(line);
        switch (key) {
            case "name":
                builder.name = requireValue(value, where, "name");
                break;
            case "displayName":
                builder.displayName = requireValue(value, where, "displayName");
                break;
            case "classes":
                builder.classes = requireValue(value, where, "classes");
                builder.classesOrigin = where;
                break;
            case "normalize":
                builder.normalize = requireValue(value, where, "normalize");
                builder.normalizeOrigin = where;
                break;
            case "methods":
                if (!value.isEmpty()) {
                    throw new ProbeDefinitionException(where,
                            "'methods:' must not have an inline value; list methods with '- ' on subsequent lines");
                }
                readMethods(cursor, builder, line);
                break;
            default:
                throw new ProbeDefinitionException(where, "Unknown key '" + key
                        + "'. Allowed probe keys are: name, displayName, classes, normalize, methods");
        }
    }

    private static void readMethods(Cursor cursor, ProbeDefinition.Builder builder, Line head) {
        Line item = cursor.peek();
        if (item == null || item.indent <= head.indent || !item.content.startsWith("- ")) {
            throw new ProbeDefinitionException(cursor.where(head),
                    "No method entries listed under 'methods:'");
        }
        int indent = item.indent;
        while (cursor.peek() != null && cursor.peek().indent == indent
                && cursor.peek().content.startsWith("- ")) {
            builder.methods.add(readOneMethod(cursor, builder));
        }
    }

    private static ProbeDefinition.MethodRule readOneMethod(Cursor cursor,
                                                            ProbeDefinition.Builder builder) {
        Line head = cursor.next();
        int bodyIndent = head.indent + dashWidth(head.content);
        String origin = cursor.where(head);

        String method = null;
        String kind = "payload";
        String payload = null;
        String payloadWhere = origin;
        String kindWhere = origin;

        Line line = new Line(head.line, bodyIndent, head.content.substring(
                dashWidth(head.content)));
        while (true) {
            String key = keyOf(line);
            String value = valueOf(line);
            String where = cursor.where(line);
            switch (key) {
                case "method":
                    method = requireValue(value, where, "method");
                    break;
                case "kind":
                    kind = requireValue(value, where, "kind");
                    kindWhere = where;
                    break;
                case "payload":
                    payload = requireValue(value, where, "payload");
                    payloadWhere = where;
                    break;
                default:
                    throw new ProbeDefinitionException(where, "Unknown key '" + key
                            + "'. Allowed method keys are: method, kind, payload");
            }
            if (cursor.peek() == null || cursor.peek().indent != bodyIndent) {
                break;
            }
            line = cursor.next();
        }

        return buildRule(method, kind, payload, origin, kindWhere, payloadWhere,
                builder.name == null ? "(unnamed)" : builder.name);
    }

    // ---------------- Inline CLI format ----------------

    /**
     * Parses inline command-line probe definitions for ad-hoc inspection without creating a file:
     * <pre>
     *   probe=dubbo:org.apache.dubbo.rpc.filter.**:invoke:arg1.getMethodName()
     * </pre>
     * Fields in order: probe name, class pattern, method name, optional payload chain, and optional
     * kind ({@code payload} or {@code split}, defaulting to {@code payload}). Multiple definitions
     * are separated by semicolons ({@code ;}).
     */
    public static List<ProbeDefinition> parseInline(String text) {
        List<ProbeDefinition> definitions = new ArrayList<>();
        for (String one : text.split(";")) {
            String trimmed = one.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            definitions.add(parseOneInline(trimmed));
        }
        if (definitions.isEmpty()) {
            throw new ProbeDefinitionException("probe=", "No probe definitions specified");
        }
        return definitions;
    }

    private static ProbeDefinition parseOneInline(String text) {
        String where = "probe=" + text;
        String[] parts = text.split(":", -1);
        if (parts.length < 3 || parts.length > 5) {
            throw new ProbeDefinitionException(where,
                    "Expected format 'name:classPattern:method[:payloadChain[:payload|split]]' separated by colons");
        }
        ProbeDefinition.Builder builder = new ProbeDefinition.Builder();
        builder.origin = where;
        builder.classesOrigin = where;
        builder.name = parts[0].trim();
        builder.classes = parts[1].trim();
        String payload = parts.length >= 4 && !parts[3].trim().isEmpty() ? parts[3].trim() : null;
        String kind = parts.length == 5 && !parts[4].trim().isEmpty() ? parts[4].trim() : "payload";
        builder.methods.add(buildRule(parts[2].trim(), kind, payload, where, where, where,
                builder.name));
        return builder.build();
    }

    // ---------------- Shared validation ----------------

    /**
     * Single validation point for method rules shared by YAML and inline CLI definitions.
     */
    private static ProbeDefinition.MethodRule buildRule(String method, String kind, String payload,
                                                        String origin, String kindWhere,
                                                        String payloadWhere, String probeName) {
        if (method == null || method.isEmpty()) {
            throw new ProbeDefinitionException(origin,
                    "Method rule for probe '" + probeName + "' is missing 'method'");
        }
        int ruleKind;
        if ("payload".equals(kind)) {
            ruleKind = ProbeDefinition.KIND_PAYLOAD;
        } else if ("split".equals(kind)) {
            ruleKind = ProbeDefinition.KIND_SPLIT;
        } else {
            throw new ProbeDefinitionException(kindWhere,
                    "'kind' must be 'payload' or 'split', got '" + kind + "'");
        }
        PayloadChain chain = null;
        if (payload != null && !payload.isEmpty()) {
            try {
                chain = PayloadChain.parse(payload);
            } catch (IllegalArgumentException e) {
                throw new ProbeDefinitionException(payloadWhere, e.getMessage());
            }
        }
        return new ProbeDefinition.MethodRule(method, ruleKind, chain, origin);
    }

    // ---------------- Minimal YAML tokenizer ----------------

    /** Non-empty, comment-stripped YAML line with its 1-based line number and leading space count. */
    private static final class Line {
        final int line;
        final int indent;
        final String content;

        Line(int line, int indent, String content) {
            this.line = line;
            this.indent = indent;
            this.content = content;
        }
    }

    private static final class Cursor {
        private final List<Line> lines;
        private final String fileName;
        private int index;

        Cursor(List<Line> lines, String fileName) {
            this.lines = lines;
            this.fileName = fileName;
        }

        Line peek() {
            return index < lines.size() ? lines.get(index) : null;
        }

        Line next() {
            return lines.get(index++);
        }

        String where(Line line) {
            return line == null ? fileName + " (end of file)" : fileName + " line " + line.line;
        }
    }

    private static List<Line> tokenize(String text) {
        List<Line> lines = new ArrayList<>();
        String[] raw = text.split("\n", -1);
        for (int i = 0; i < raw.length; i++) {
            String one = raw[i].replace("\r", "");
            if (one.indexOf('\t') >= 0) {
                throw new ProbeDefinitionException("line " + (i + 1),
                        "Indentation must not use tab characters; YAML requires spaces");
            }
            int indent = 0;
            while (indent < one.length() && one.charAt(indent) == ' ') {
                indent++;
            }
            String content = one.substring(indent).trim();
            if (content.isEmpty() || content.startsWith("#")) {
                continue;
            }
            int comment = content.indexOf(" #");
            if (comment > 0) {
                content = content.substring(0, comment).trim();
            }
            lines.add(new Line(i + 1, indent, content));
        }
        return lines;
    }

    /** Width of the leading '-' plus trailing spaces, determining child key indentation. */
    private static int dashWidth(String content) {
        int width = 1;
        while (width < content.length() && content.charAt(width) == ' ') {
            width++;
        }
        return width;
    }

    private static String keyOf(Line line) {
        int colon = line.content.indexOf(':');
        if (colon <= 0) {
            throw new ProbeDefinitionException("line " + line.line,
                    "Expected 'key: value' syntax: " + line.content);
        }
        return line.content.substring(0, colon).trim();
    }

    private static String valueOf(Line line) {
        int colon = line.content.indexOf(':');
        String value = line.content.substring(colon + 1).trim();
        if (value.length() >= 2 && (value.charAt(0) == '"' || value.charAt(0) == '\'')
                && value.charAt(value.length() - 1) == value.charAt(0)) {
            value = value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String requireValue(String value, String where, String key) {
        if (value.isEmpty()) {
            throw new ProbeDefinitionException(where, "Value for '" + key + "' must not be empty");
        }
        return value;
    }
}
