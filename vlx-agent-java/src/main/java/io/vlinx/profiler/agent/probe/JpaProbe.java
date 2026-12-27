package io.vlinx.profiler.agent.probe;

/**
 * JPA / Hibernate probe: splits persistence operations into their own Call Tree context layer.
 *
 * <p>Whereas {@link JdbcProbe} shows which SQL statement is slow without revealing what ORM
 * operation triggered it, {@code JpaProbe} acts as a <b>split probe</b> so every SQL statement
 * executed beneath a persistence operation is attributed to that operation (for example,
 * {@code GET /orders/{} > Order.findByCity}). This surfaces N+1 query patterns where a single JPA
 * operation or lazy association initialization triggers hundreds of underlying SQL queries.
 *
 * <p>Intercepts Hibernate session/query/lazy-initializer entry points and JPA {@code EntityManager}
 * methods above the JDBC layer so SQL execution time itself is still measured once by {@link JdbcProbe}.
 */
final class JpaProbe implements Probe, ProbeRegistry.PrefixHinted {

    static final int EVENT_QUERY = 0;
    static final int EVENT_FIND = 1;
    static final int EVENT_FLUSH = 2;
    static final int EVENT_LAZY = 3;

    @Override
    public String name() {
        return "jpa";
    }

    @Override
    public String displayName() {
        return "JPA / Hibernate";
    }

    /**
     * Split probe: intercepted JPA operations establish a split context under which nested JDBC SQL
     * events are grouped.
     */
    @Override
    public boolean isSplit() {
        return true;
    }

    /**
     * Payloads are entity/operation names or JPQL templates rather than raw literal SQL, so SQL
     * normalization is not applied.
     */
    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{
                "org/hibernate/internal/", "org/hibernate/query/", "org/hibernate/proxy/",
                "org/hibernate/engine/spi/", "org/hibernate/event/internal/",
                "jakarta/persistence/", "javax/persistence/",
                "org/springframework/data/jpa/repository/support/",
        };
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        for (String prefix : classPrefixes()) {
            if (internalClassName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        if ((access & 0x0400) != 0 || (access & 0x0100) != 0) {
            return null;
        }

        // Query execution: resolve JPQL/HQL string from the Query receiver ('this')
        if (isQueryExecution(internalClassName, methodName)) {
            return new InterceptPlan(InterceptPlan.KIND_SPLIT, EVENT_QUERY, -1, RECEIVER_ARG);
        }

        // Primary-key lookup: parameter 0 is the entity Class
        if (("find".equals(methodName) || "get".equals(methodName) || "load".equals(methodName))
                && descriptor.startsWith("(Ljava/lang/Class;")) {
            return new InterceptPlan(InterceptPlan.KIND_SPLIT, EVENT_FIND, -1, 0);
        }

        // Lazy proxy initialization: essential for capturing N+1 selects triggered while iterating
        // results after getResultList() has already returned and closed its query split scope.
        if ("initialize".equals(methodName) && "()V".equals(descriptor)
                && internalClassName.contains("LazyInitializer")) {
            return new InterceptPlan(InterceptPlan.KIND_SPLIT, EVENT_LAZY, -1, RECEIVER_ARG);
        }

        // Session flush: often the point where batched INSERT/UPDATE/DELETE SQL is actually issued
        if ("flush".equals(methodName) && "()V".equals(descriptor)
                && internalClassName.startsWith("org/hibernate/internal/")) {
            return new InterceptPlan(InterceptPlan.KIND_SPLIT, EVENT_FLUSH, -1);
        }

        return null;
    }

    private static boolean isQueryExecution(String internalClassName, String methodName) {
        if (!internalClassName.startsWith("org/hibernate/query/")
                && !internalClassName.startsWith("jakarta/persistence/")) {
            return false;
        }
        switch (methodName) {
            case "getResultList":
            case "getSingleResult":
            case "getSingleResultOrNull":
            case "getResultStream":
            case "executeUpdate":
            case "list":
            case "uniqueResult":
                return true;
            default:
                return false;
        }
    }

    /** Matches {@code HttpClientProbe.RECEIVER_ARG}: resolve payload from {@code this}. */
    private static final int RECEIVER_ARG = -2;

    /**
     * Resolve a descriptive operation label from an entity {@link Class}, Hibernate
     * {@code LazyInitializer}, or JPA/Hibernate {@code Query} object using side-effect-free no-arg
     * getters.
     */
    @Override
    public String resolvePayload(Object source) {
        if (source == null) {
            return null;
        }
        if (source instanceof Class) {
            return ((Class<?>) source).getSimpleName();
        }
        // Hibernate LazyInitializer exposes getEntityName(); label explicitly as a lazy load
        // so implicit proxy initialization is distinguishable from explicit EntityManager.find().
        String entity = callString(source, "getEntityName");
        if (entity != null) {
            int dot = entity.lastIndexOf('.');
            return "lazy load " + (dot < 0 ? entity : entity.substring(dot + 1));
        }
        for (String name : new String[]{"getQueryString", "getQueryStringOrNull", "toString"}) {
            try {
                java.lang.reflect.Method method = source.getClass().getMethod(name);
                if (method.getParameterCount() != 0
                        || method.getReturnType() != String.class) {
                    continue;
                }
                Object text = method.invoke(source);
                if (text instanceof String && !((String) text).isEmpty()) {
                    return (String) text;
                }
            } catch (Throwable ignored) {
                // Try next candidate method
            }
        }
        return source.getClass().getSimpleName();
    }

    /** Invoke a public no-arg {@code String}-returning method, or return {@code null} on failure. */
    private static String callString(Object target, String methodName) {
        try {
            java.lang.reflect.Method method = target.getClass().getMethod(methodName);
            if (method.getParameterCount() != 0 || method.getReturnType() != String.class) {
                return null;
            }
            method.setAccessible(true);
            Object value = method.invoke(target);
            return value instanceof String && !((String) value).isEmpty() ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
