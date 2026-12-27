package io.vlinx.profiler.snapshot;

/**
 * Cursor over aggregated exception throw sites.
 *
 * <p>Each record represents an exception type thrown from a specific bytecode location along
 * with its total throw count, pre-aggregated during recording (see
 * {@code VlxFormat.SECTION_EXCEPTIONS}).
 *
 * <p>Records are ordered by descending throw count, so index 0 is the hottest throw site.
 *
 * <p>Provides indexed random-access getters ({@code *At}) to support sorting, pagination,
 * and drill-down directly in the UI.
 */
public final class ExceptionSiteCursor {

    private final StringPool strings;
    private final ClassTable classes;
    private final MethodTable methods;
    private final int[] classId;
    private final int[] methodIdx;
    private final int[] location;
    private final int[] stackId;
    private final long[] count;
    private final long[] firstNanos;
    private final long[] lastNanos;
    private final long[] uncaughtCount;

    public ExceptionSiteCursor(StringPool strings, ClassTable classes, MethodTable methods,
                               int[] classId, int[] methodIdx, int[] location, int[] stackId,
                               long[] count, long[] firstNanos, long[] lastNanos,
                               long[] uncaughtCount) {
        this.strings = strings;
        this.classes = classes;
        this.methods = methods;
        this.classId = classId;
        this.methodIdx = methodIdx;
        this.location = location;
        this.stackId = stackId;
        this.count = count;
        this.firstNanos = firstNanos;
        this.lastNanos = lastNanos;
        this.uncaughtCount = uncaughtCount;
    }

    public static ExceptionSiteCursor empty(StringPool strings, ClassTable classes,
                                            MethodTable methods) {
        return new ExceptionSiteCursor(strings, classes, methods, new int[0], new int[0],
                new int[0], new int[0], new long[0], new long[0], new long[0], new long[0]);
    }

    public int count() {
        return classId.length;
    }

    /** Dotted exception class name, such as {@code java.lang.NumberFormatException}. */
    public String exceptionClassAt(int i) {
        return classes.displayName(classId[i]);
    }

    public int classIdAt(int i) {
        return classId[i];
    }

    /** Qualified method where the exception was thrown, such as {@code com.acme.Parser.parse}. */
    public String throwSiteAt(int i) {
        int m = methodIdx[i];
        if (m < 0 || m >= methods.size()) {
            return "";
        }
        return methods.dottedClassName(m) + "." + methods.methodName(m);
    }

    /** Source file of the throw site, or empty string if unknown. */
    public String sourceFileAt(int i) {
        int m = methodIdx[i];
        return m >= 0 && m < methods.size() ? methods.sourceFile(m) : "";
    }

    public int methodIdxAt(int i) {
        return methodIdx[i];
    }

    /** Bytecode index (BCI) within the throwing method. */
    public int locationAt(int i) {
        return location[i];
    }

    /** Stack trace ID captured on the first throw, or -1 if unavailable. */
    public int stackIdAt(int i) {
        return stackId[i];
    }

    /** Total number of times thrown from this site. */
    public long countAt(int i) {
        return count[i];
    }

    public long firstNanosAt(int i) {
        return firstNanos[i];
    }

    public long lastNanosAt(int i) {
        return lastNanos[i];
    }

    /**
     * Number of throws from this site that went uncaught.
     *
     * <p>Uncaught counts separate genuine failures from exceptions used for internal control
     * flow that are immediately caught up the stack.
     */
    public long uncaughtCountAt(int i) {
        return uncaughtCount[i];
    }

    /** Total throws across all sites. */
    public long totalCount() {
        long total = 0;
        for (long c : count) {
            total += c;
        }
        return total;
    }

    StringPool strings() {
        return strings;
    }
}
