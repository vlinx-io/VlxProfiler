package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Resolves zero-argument getter methods along public types and interfaces, suitable for per-class caching.
 *
 * <p>Why the {@link Method} must be obtained from a <b>public</b> declaring type: many framework
 * implementation classes are package-private (for example Tomcat's {@code RequestFacade} or internal
 * HTTP client classes), and invoking a {@link Method} obtained directly from a non-public class throws
 * {@link IllegalAccessException}.
 *
 * <p>Return types are strictly constrained: intermediate links must return reference types so the
 * chain can continue, and the terminal link must return {@link String} or a primitive type. Arbitrary
 * objects are rejected because converting them would require calling {@code toString()}, executing
 * arbitrary user code on the application hot path.
 */
final class PayloadAccessors {

    /** Sentinel cached when no valid accessor exists so failed lookups are not repeated. */
    static final Method NONE;

    static {
        try {
            NONE = PayloadAccessors.class.getDeclaredMethod("none");
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private PayloadAccessors() {
    }

    @SuppressWarnings("unused")
    private static void none() {
    }

    /**
     * Finds a public zero-argument method named {@code name} on {@code type}'s public superclasses
     * or interfaces.
     *
     * @param last whether this is the final link in the chain (determines allowed return types)
     * @return the resolved {@link Method}, or {@link #NONE} if absent or return-type incompatible
     */
    static Method find(Class<?> type, String name, boolean last) {
        for (Class<?> candidate = type; candidate != null; candidate = candidate.getSuperclass()) {
            Method found = lookup(candidate, name, last);
            if (found != null) {
                return found;
            }
            for (Class<?> iface : candidate.getInterfaces()) {
                found = lookup(iface, name, last);
                if (found != null) {
                    return found;
                }
            }
        }
        return NONE;
    }

    private static Method lookup(Class<?> owner, String name, boolean last) {
        if (!Modifier.isPublic(owner.getModifiers())) {
            return null;
        }
        Method method;
        try {
            method = owner.getMethod(name);
        } catch (NoSuchMethodException e) {
            return null;
        }
        if (method.getParameterCount() != 0) {
            return null;
        }
        Class<?> returnType = method.getReturnType();
        if (returnType == void.class) {
            return null;
        }
        if (last) {
            return returnType == String.class || returnType.isPrimitive() ? method : null;
        }
        return returnType.isPrimitive() ? null : method;
    }

    /**
     * Converts the terminal link's return value to a payload string.
     *
     * <p>Checks boxed JDK primitive wrapper types explicitly rather than calling
     * {@code value.toString()} on arbitrary objects. Wrapper formatting runs deterministic JDK
     * code, whereas arbitrary {@code toString()} calls would execute application code on the hot path.
     *
     * <p>Method resolution already restricts terminal return types to {@link String} or primitives
     * (boxed by reflection); any unexpected type yields {@code null}.
     */
    static String stringify(Object value) {
        if (value instanceof String) {
            return (String) value;
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Boolean
                || value instanceof Double || value instanceof Float || value instanceof Short
                || value instanceof Byte || value instanceof Character) {
            return String.valueOf(value);
        }
        return null;
    }
}
