package io.vlinx.profiler.snapshot;

/**
 * Method dictionary table. A method ID is its index in this table, referenced by all stack frames.
 *
 * <p>Stored as columnar {@code int[]} arrays rather than per-method objects so snapshots with
 * hundreds of thousands of methods avoid per-entry object header overhead and remain cache-friendly.
 */
public final class MethodTable {

    /** Bit 0: native method. */
    public static final int FLAG_NATIVE = 1;
    /** Bit 1: compiler-generated synthetic method (such as a lambda bridge). */
    public static final int FLAG_SYNTHETIC = 1 << 1;
    /** Bit 2: inlined by JIT compilation. */
    public static final int FLAG_INLINED = 1 << 2;

    private static final String LEGACY_UNWIND_INTERNAL = "vlx/\u6808\u56de\u6eaf\u5931\u8d25";
    private static final String LEGACY_UNWIND_DOTTED = "vlx.\u6808\u56de\u6eaf\u5931\u8d25";

    private final StringPool strings;
    private final int[] classNameIdx;
    private final int[] methodNameIdx;
    private final int[] signatureIdx;
    private final int[] sourceFileIdx;
    private final int[] flags;

    public MethodTable(StringPool strings, int[] classNameIdx, int[] methodNameIdx,
                       int[] signatureIdx, int[] sourceFileIdx, int[] flags) {
        this.strings = strings;
        this.classNameIdx = classNameIdx;
        this.methodNameIdx = methodNameIdx;
        this.signatureIdx = signatureIdx;
        this.sourceFileIdx = sourceFileIdx;
        this.flags = flags;
    }

    public static MethodTable empty(StringPool strings) {
        int[] none = new int[0];
        return new MethodTable(strings, none, none, none, none, none);
    }

    public int size() {
        return classNameIdx.length;
    }

    /** Returns the JVM internal class name, such as {@code java/lang/String}. */
    public String className(int methodId) {
        return normalizeClassName(strings.get(classNameIdx[methodId]));
    }

    public String methodName(int methodId) {
        String rawClass = strings.get(classNameIdx[methodId]);
        String rawMethod = strings.get(methodNameIdx[methodId]);
        return normalizeMethodName(rawClass, rawMethod);
    }

    public String signature(int methodId) {
        return strings.get(signatureIdx[methodId]);
    }

    public String sourceFile(int methodId) {
        return strings.get(sourceFileIdx[methodId]);
    }

    public int flags(int methodId) {
        return flags[methodId];
    }

    public boolean isNative(int methodId) {
        return (flags[methodId] & FLAG_NATIVE) != 0;
    }

    /** String-pool index of the class name, usable as a fast integer key when grouping by class. */
    public int classNameIndex(int methodId) {
        return classNameIdx[methodId];
    }

    /** Display method name formatted as {@code com.example.Foo.bar()}. */
    public String displayName(int methodId) {
        return dottedClassName(methodId) + "." + methodName(methodId) + "()";
    }

    /** Dotted class name obtained by replacing {@code '/'} with {@code '.'}. */
    public String dottedClassName(int methodId) {
        return className(methodId).replace('/', '.');
    }

    /** Dotted package name (such as {@code com.example}), or empty string for the default package. */
    public String packageName(int methodId) {
        String cls = className(methodId);
        int slash = cls.lastIndexOf('/');
        return slash < 0 ? "" : cls.substring(0, slash).replace('/', '.');
    }

    private static String normalizeClassName(String raw) {
        if (LEGACY_UNWIND_INTERNAL.equals(raw)) {
            return "vlx/Unwind";
        }
        if (LEGACY_UNWIND_DOTTED.equals(raw)) {
            return "vlx.Unwind";
        }
        return raw;
    }

    private static String normalizeMethodName(String rawClass, String rawMethod) {
        if (!LEGACY_UNWIND_INTERNAL.equals(rawClass)
                && !LEGACY_UNWIND_DOTTED.equals(rawClass)
                && !"vlx/Unwind".equals(rawClass)
                && !"vlx.Unwind".equals(rawClass)) {
            return rawMethod;
        }
        return switch (rawMethod) {
            case "\u6808\u8303\u56f4\u8d8a\u754c" -> "stackOutOfBounds";
            case "\u7f16\u8bd1\u5e27\u4e0d\u53ef\u89e3\u8bfb" -> "unreadableCompiledFrame";
            case "\u7591\u4f3ccontinuation\u8fb9\u754c" -> "continuationBoundary";
            case "\u5e27\u5730\u5740\u672a\u5bf9\u9f50" -> "misalignedFrame";
            case "\u975e\u6cd5\u8bbf\u95ee\u539f\u56e0\u4e0d\u660e" -> "unknownFault";
            case "GC\u8fdb\u884c\u4e2d" -> "gcActive";
            case "Java\u6808\u72b6\u6001\u672a\u77e5" -> "unknownJavaState";
            case "Java\u6808\u4e0d\u53ef\u904d\u5386" -> "notWalkableJava";
            case "\u6b63\u5728\u53bb\u4f18\u5316" -> "deoptimizing";
            case "\u6b63\u5728\u8fdb\u5b89\u5168\u70b9" -> "safepoint";
            default -> rawMethod;
        };
    }
}
