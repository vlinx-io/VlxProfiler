package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Resolves public parameterized header getter/setter methods for reading and writing
 * {@code traceparent}.
 *
 * <p>Kept separate from {@link PayloadAccessors}, which looks up zero-argument getters with strict
 * return-type constraints, whereas trace propagation needs parameterized methods such as
 * {@code setStringProperty(String, String)}, {@code getStringProperty(String)}, and
 * {@code add(String, byte[])}.
 *
 * <p>Enforces the same rule: <b>the {@link Method} handle must be obtained from a {@code public}
 * declaring type</b>. Middleware implementations are frequently package-private; invoking a
 * {@link Method} obtained directly from a non-public class throws {@link IllegalAccessException},
 * which probe hooks swallow -- silently breaking cross-process trace correlation.
 */
final class TraceAccessors {

    /** Sentinel cached when a method lookup fails so misses are not repeated on every call. */
    static final Method NONE;

    static {
        try {
            NONE = TraceAccessors.class.getDeclaredMethod("none");
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private TraceAccessors() {
    }

    @SuppressWarnings("unused")
    private static void none() {
    }

    /**
     * Walks {@code type}'s superclass chain and all implemented interfaces to find a {@code public}
     * declaration of {@code name(params)}.
     *
     * @return matching {@link Method}, or {@link #NONE} if not found (never {@code null}, so the
     *         result can be stored directly in {@link ClassValue})
     */
    static Method find(Class<?> type, String name, Class<?>... params) {
        for (Class<?> candidate = type; candidate != null; candidate = candidate.getSuperclass()) {
            Method found = lookup(candidate, name, params);
            if (found != null) {
                return found;
            }
            for (Class<?> iface : allInterfaces(candidate)) {
                found = lookup(iface, name, params);
                if (found != null) {
                    return found;
                }
            }
        }
        return NONE;
    }

    private static Method lookup(Class<?> owner, String name, Class<?>[] params) {
        if (!Modifier.isPublic(owner.getModifiers())) {
            return null;
        }
        try {
            return owner.getMethod(name, params);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    /**
     * Collects all interfaces implemented directly or indirectly by {@code type}.
     *
     * <p>Super-interfaces must be traversed recursively: for example, a JMS message implementation
     * implements {@code TextMessage}, while {@code setStringProperty} is declared on its parent
     * interface {@code Message}.
     */
    private static java.util.List<Class<?>> allInterfaces(Class<?> type) {
        java.util.List<Class<?>> out = new java.util.ArrayList<>();
        collect(type, out);
        return out;
    }

    private static void collect(Class<?> type, java.util.List<Class<?>> out) {
        for (Class<?> iface : type.getInterfaces()) {
            if (out.contains(iface)) {
                continue;
            }
            out.add(iface);
            collect(iface, out);
        }
    }
}
