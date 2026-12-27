package io.vlinx.profiler.engine.objectset;

/**
 * Formats internal JVM class descriptors into human-readable Java source names.
 *
 * <p>Snapshots store JVMTI class signatures with outer {@code L} and {@code ;} stripped. Ordinary
 * classes remain readable ({@code java/util/ArrayList}), whereas array descriptors such as
 * {@code [B} ({@code byte[]}) or {@code [[Ljava/lang/String;} ({@code String[][]}) are cryptic if
 * rendered raw in UI views.
 *
 * <p>Passing class names through {@link #pretty(String)} before display normalizes slashes to dots
 * and formats array descriptors using {@code ElementType[]} syntax.
 */
public final class ClassNames {

    private ClassNames() {
    }

    /**
     * Converts a JVM class name or array descriptor into Java source notation.
     *
     * <p>Idempotent: names already in Java source notation are returned unchanged.
     */
    public static String pretty(String jvmName) {
        if (jvmName == null || jvmName.isEmpty()) {
            return "";
        }
        if (jvmName.charAt(0) != '[') {
            return jvmName.replace('/', '.');
        }
        int dimensions = 0;
        while (dimensions < jvmName.length() && jvmName.charAt(dimensions) == '[') {
            dimensions++;
        }
        if (dimensions >= jvmName.length()) {
            return jvmName;   // Brackets only (malformed signature); return verbatim
        }
        String element = elementName(jvmName.substring(dimensions));
        StringBuilder sb = new StringBuilder(element.length() + dimensions * 2);
        sb.append(element);
        for (int i = 0; i < dimensions; i++) {
            sb.append("[]");
        }
        return sb.toString();
    }

    private static String elementName(String descriptor) {
        char c = descriptor.charAt(0);
        return switch (c) {
            case 'B' -> "byte";
            case 'C' -> "char";
            case 'D' -> "double";
            case 'F' -> "float";
            case 'I' -> "int";
            case 'J' -> "long";
            case 'S' -> "short";
            case 'Z' -> "boolean";
            case 'L' -> {
                // Non-array class entries already had outer L...; stripped when written,
                // whereas array element descriptors retain L...;, so strip them here.
                String body = descriptor.endsWith(";")
                        ? descriptor.substring(1, descriptor.length() - 1)
                        : descriptor.substring(1);
                yield body.replace('/', '.');
            }
            default -> descriptor.replace('/', '.');
        };
    }
}
