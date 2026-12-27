package io.vlinx.profiler.agent.transform;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;

/**
 * Class-loader-aware {@link ClassWriter} for safe stack map frame computation inside an agent.
 *
 * <p>Adding try-finally blocks during probe instrumentation introduces new branch targets and
 * requires {@code COMPUTE_FRAMES}. ASM's default {@link #getCommonSuperClass} calls
 * {@code Class.forName} using ASM's own class loader, which fails in multi-loader applications
 * (such as servlet containers using {@code WebappClassLoader}) where application types are
 * invisible to the agent's loader, and risks triggering class-loading cycles or deadlocks.
 *
 * <p>This subclass enforces three rules: resolve types via the target class's own loader;
 * <b>never attempt to load the class currently being transformed</b>; and fall back to
 * {@code java/lang/Object} whenever resolution fails (producing a wider but verifier-valid stack
 * frame rather than aborting instrumentation).
 *
 * <h2>Why the class currently being defined must never be loaded</h2>
 *
 * <p>{@code ClassFileTransformer.transform} runs while the JVM is in the middle of defining the
 * target class. Calling {@code Class.forName} on that same class name re-enters class definition
 * on the same loader and throws:
 *
 * <pre>
 * java.lang.LinkageError: loader 'app' attempted duplicate abstract class definition
 *   for org.apache.catalina.core.ContainerBase
 * </pre>
 *
 * <p>Unlike missing a probe event, a {@code LinkageError} during startup aborts the target
 * application outright. Returning {@code java/lang/Object} whenever either operand matches
 * {@link #currentClass} eliminates duplicate-definition failures completely.
 */
public final class SafeClassWriter extends ClassWriter {

    private final ClassLoader classLoader;
    /** Internal name of the class currently being transformed; never passed to {@code Class.forName}. */
    private final String currentClass;

    public SafeClassWriter(ClassReader reader, ClassLoader classLoader, int flags) {
        this(reader, classLoader, flags, reader == null ? null : reader.getClassName());
    }

    public SafeClassWriter(ClassReader reader, ClassLoader classLoader, int flags,
                           String currentClass) {
        super(reader, flags);
        // A null loader represents the bootstrap class loader; fall back to the system loader for lookups.
        this.classLoader = classLoader != null ? classLoader
                : ClassLoader.getSystemClassLoader();
        this.currentClass = currentClass;
    }

    @Override
    protected String getCommonSuperClass(String type1, String type2) {
        if (type1.equals(type2)) {
            return type1;
        }
        // Never trigger Class.forName on the class currently being defined; return Object conservatively.
        if (type1.equals(currentClass) || type2.equals(currentClass)) {
            return "java/lang/Object";
        }
        try {
            Class<?> c1 = Class.forName(type1.replace('/', '.'), false, classLoader);
            Class<?> c2 = Class.forName(type2.replace('/', '.'), false, classLoader);

            if (c1.isAssignableFrom(c2)) {
                return type1;
            }
            if (c2.isAssignableFrom(c1)) {
                return type2;
            }
            if (c1.isInterface() || c2.isInterface()) {
                return "java/lang/Object";
            }
            Class<?> current = c1;
            do {
                current = current.getSuperclass();
                if (current == null) {
                    return "java/lang/Object";
                }
            } while (!current.isAssignableFrom(c2));
            return current.getName().replace('.', '/');
        } catch (Throwable t) {
            // Fall back to java/lang/Object so unresolved types produce a wider valid frame rather than failing.
            return "java/lang/Object";
        }
    }
}
