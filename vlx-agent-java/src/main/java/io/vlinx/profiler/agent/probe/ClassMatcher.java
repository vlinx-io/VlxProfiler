package io.vlinx.profiler.agent.probe;

/**
 * Compiles a user-supplied class name pattern into a fast, regex-free matcher.
 *
 * <p>{@link Probe#matchesClass} runs once for every loaded class -- tens of thousands of times during
 * target application startup. Running {@code java.util.regex.Pattern} on that path adds hundreds of
 * milliseconds of startup overhead. Patterns are therefore compiled up front into constant-time
 * {@code startsWith} / {@code endsWith} checks with zero runtime pattern parsing.
 *
 * <p>Only three forms are accepted; arbitrary wildcards are rejected intentionally rather than
 * falling back to regex or backtracking on the class-load hot path:
 *
 * <table>
 *   <tr><td>{@code com.example.foo.Bar}</td><td>Exact class name</td></tr>
 *   <tr><td>{@code com.example.**}</td><td>Package and all of its subpackages</td></tr>
 *   <tr><td>{@code com.example.*Service}</td><td>Classes in that exact package (excluding subpackages) whose simple name ends with {@code Service}</td></tr>
 * </table>
 */
public final class ClassMatcher {

    /** Exact match on a single class name. */
    private static final int EXACT = 0;
    /** Match a package prefix, including subpackages. */
    private static final int PACKAGE = 1;
    /** Match classes with a simple-name suffix in a single package (excluding subpackages). */
    private static final int SIMPLE_SUFFIX = 2;

    private final int form;
    /** Original user-supplied pattern string for diagnostics and logs. */
    private final String pattern;
    /** JVM internal-name prefix (slash-separated); equals the full internal name for {@link #EXACT}. */
    private final String prefix;
    private final String suffix;

    private ClassMatcher(int form, String pattern, String prefix, String suffix) {
        this.form = form;
        this.pattern = pattern;
        this.prefix = prefix;
        this.suffix = suffix;
    }

    /**
     * Compile a class name pattern string.
     *
     * @throws IllegalArgumentException if the pattern is not one of the three supported forms
     */
    public static ClassMatcher compile(String raw) {
        String pattern = raw == null ? "" : raw.trim();
        if (pattern.isEmpty()) {
            throw new IllegalArgumentException("Class name pattern is empty");
        }
        if (pattern.indexOf('/') >= 0) {
            throw new IllegalArgumentException(
                    "Class name pattern must use dots (com.example.**), not slashes: " + pattern);
        }

        if (pattern.endsWith(".**")) {
            String pkg = pattern.substring(0, pattern.length() - 3);
            requireNoStar(pkg, pattern);
            if (pkg.isEmpty()) {
                throw new IllegalArgumentException("Package prefix cannot be empty; "
                        + "use com.example.** rather than ** (which would scan every class in the JVM)");
            }
            return new ClassMatcher(PACKAGE, pattern, pkg.replace('.', '/') + "/", null);
        }

        int lastDot = pattern.lastIndexOf('.');
        String simple = lastDot < 0 ? pattern : pattern.substring(lastDot + 1);
        if (simple.startsWith("*")) {
            String pkg = lastDot < 0 ? "" : pattern.substring(0, lastDot);
            requireNoStar(pkg, pattern);
            String tail = simple.substring(1);
            if (tail.isEmpty() || tail.indexOf('*') >= 0) {
                throw new IllegalArgumentException("Simple-name wildcards only support the "
                        + "*Suffix form (com.example.*Service): " + pattern);
            }
            if (pkg.isEmpty()) {
                throw new IllegalArgumentException(
                        "*Suffix patterns require a package prefix (com.example.*Service): "
                        + pattern);
            }
            return new ClassMatcher(SIMPLE_SUFFIX, pattern, pkg.replace('.', '/') + "/", tail);
        }

        requireNoStar(pattern, pattern);
        return new ClassMatcher(EXACT, pattern, pattern.replace('.', '/'), null);
    }

    private static void requireNoStar(String part, String pattern) {
        if (part.indexOf('*') >= 0) {
            throw new IllegalArgumentException("Only three pattern forms are supported: exact class name, "
                    + "com.example.**, and com.example.*Service. Arbitrary wildcards require regex or "
                    + "backtracking on every class load. Got: " + pattern);
        }
    }

    /**
     * Check whether the given JVM internal class name (slash-separated) matches this pattern.
     *
     * <p>All three forms execute in a few prefix/suffix comparisons with no allocations or loops.
     */
    public boolean matches(String internalClassName) {
        switch (form) {
            case EXACT:
                return prefix.equals(internalClassName);
            case PACKAGE:
                return internalClassName.startsWith(prefix);
            case SIMPLE_SUFFIX:
                // Exclude subpackages: com.example.*Service must not match com.example.inner.FooService
                return internalClassName.startsWith(prefix)
                        && internalClassName.endsWith(suffix)
                        && internalClassName.indexOf('/', prefix.length()) < 0;
            default:
                return false;
        }
    }

    /**
     * Return the internal-name prefix registered in {@link ProbeRegistry}'s fast prefix filter.
     *
     * <p>Without registering this prefix, the first-stage filter would skip candidate classes before
     * consulting custom probes.
     */
    public String prefix() {
        return prefix;
    }

    /** Return the original user-supplied pattern string. */
    public String pattern() {
        return pattern;
    }

    @Override
    public String toString() {
        return pattern;
    }
}
