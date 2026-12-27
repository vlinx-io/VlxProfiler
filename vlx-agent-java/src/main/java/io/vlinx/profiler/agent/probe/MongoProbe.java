package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;
import java.util.List;

/**
 * MongoDB probe: records every database operation executed against the server, grouped by
 * {@code database.collection action}.
 *
 * <p>Payloads have the form {@code shop.orders find}. All three parts come from the operation
 * object: {@code getNamespace()} supplies the database and collection name, and the operation
 * class's simple name supplies the action.
 *
 * <h2>Interception Layer (Why Not {@code find()})</h2>
 *
 * <p>{@code MongoCollection.find(...)} looks like the natural target, but it is <b>lazy</b>:
 * it returns a {@code FindIterable} and does not send any query until iteration begins.
 * Instrumenting {@code find()} would measure a few hundred nanoseconds of iterator allocation
 * rather than database latency.
 *
 * <p>The first version of the JPA probe hit the same pitfall by instrumenting
 * {@code getResultList()}, leaving lazy-loaded SQL unattributed.
 *
 * <p>Instead, this probe instruments {@code OperationExecutor.execute(...)}, through which all
 * operations pass synchronously for an actual server round-trip. All four overloads are matched:
 * read and write, with and without a client session.
 *
 * <h2>Query Filters Excluded From Payloads</h2>
 *
 * <p>A query filter is a BSON document that would expand into hundreds of distinct templates and
 * <b>may contain sensitive user data</b>. Only the operation shape is recorded, never filter values.
 */
final class MongoProbe implements Probe, ProbeRegistry.PrefixHinted {

    static final int EVENT_OPERATION = 0;

    /** Per-class cached reflective accessors on operation objects. Method lookup is far more expensive than invocation. */
    private static final ClassValue<Accessor> ACCESSORS = new ClassValue<Accessor>() {
        @Override
        protected Accessor computeValue(Class<?> type) {
            return Accessor.of(type);
        }
    };

    @Override
    public String name() {
        return "mongodb";
    }

    @Override
    public String displayName() {
        return "MongoDB";
    }

    /**
     * Payloads have the form {@code db.collection action} and are already template-level with no
     * literal values to strip.
     *
     * <p>Digits in collection names are part of the identifier (e.g. sharded collections such as
     * {@code orders_2024}); normalizing them would merge distinct collections together.
     */
    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_RAW;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{"com/mongodb/client/internal/"};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        return internalClassName.startsWith("com/mongodb/client/internal/");
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        // Skip abstract and native methods (no method body). OperationExecutor itself is an interface;
        // the instrumented class is its concrete implementation (e.g. MongoClientDelegate$DelegateOperationExecutor in 5.0.1).
        if ((access & 0x0400) != 0 || (access & 0x0100) != 0) {
            return null;
        }
        // Skip bridge and synthetic methods so type-erased bridges do not double-count an operation.
        if ((access & 0x0040) != 0 || (access & 0x1000) != 0) {
            return null;
        }
        if (!"execute".equals(methodName) || !takesOperation(descriptor)) {
            return null;
        }
        // Argument 0 is the ReadOperation or WriteOperation; query the payload from it.
        return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_OPERATION, -1, 0);
    }

    /**
     * Checks whether the first parameter of {@code execute} is a MongoDB operation object.
     *
     * <p>Matches by parameter type rather than overload count because overload sets vary across
     * driver versions, whereas all target overloads take {@code ReadOperation} or {@code WriteOperation}
     * first. Prior to 5.x these interfaces lived under {@code com.mongodb.operation}; both packages
     * are accepted.
     */
    private static boolean takesOperation(String descriptor) {
        return descriptor.startsWith("(Lcom/mongodb/internal/operation/ReadOperation;")
                || descriptor.startsWith("(Lcom/mongodb/internal/operation/WriteOperation;")
                || descriptor.startsWith("(Lcom/mongodb/operation/ReadOperation;")
                || descriptor.startsWith("(Lcom/mongodb/operation/WriteOperation;");
    }

    /**
     * Extracts {@code db.collection action} from an operation instance.
     *
     * <p>Invokes only zero-argument getter methods. Never calls {@code execute} or {@code toString},
     * which could trigger side effects or re-run application logic.
     */
    @Override
    public String resolvePayload(Object source) {
        if (source == null) {
            return null;
        }
        Accessor accessor = ACCESSORS.get(source.getClass());
        String action = accessor.action;
        if (accessor.writeRequests != null) {
            // Inserts, updates, and deletes all use MixedBulkWriteOperation internally.
            // Relying on the class name alone would merge all three write types into one bucket;
            // inspecting the first write request distinguishes them at the cost of one List.get(0).
            String kind = writeKind(accessor, source);
            if (kind != null) {
                action = kind;
            }
        }
        String namespace = namespaceOf(accessor, source);
        return namespace == null ? action : namespace + " " + action;
    }

    private static String namespaceOf(Accessor accessor, Object operation) {
        if (accessor.namespace == null) {
            return null;
        }
        try {
            Object ns = accessor.namespace.invoke(operation);
            if (ns == null) {
                return null;
            }
            Method fullName = ns.getClass().getMethod("getFullName");
            Object value = fullName.invoke(ns);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Returns the lower-case type of the first request in a bulk write (insert/update/replace/delete), or null. */
    private static String writeKind(Accessor accessor, Object operation) {
        try {
            Object requests = accessor.writeRequests.invoke(operation);
            if (!(requests instanceof List) || ((List<?>) requests).isEmpty()) {
                return null;
            }
            Object first = ((List<?>) requests).get(0);
            Method getType = first.getClass().getMethod("getType");
            Object type = getType.invoke(first);
            if (!(type instanceof Enum)) {
                return null;
            }
            // INSERT / UPDATE / REPLACE / DELETE
            return ((Enum<?>) type).name().toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Cached reflective handles for extracting payload metadata from an operation class. */
    private static final class Accessor {
        /** {@code getNamespace()}, or null for database-wide operations such as listing database names. */
        final Method namespace;
        /** {@code getWriteRequests()}, present only on bulk write operation classes. */
        final Method writeRequests;
        /** Operation name derived from the class name, e.g. {@code FindOperation} -> {@code find}. */
        final String action;

        Accessor(Method namespace, Method writeRequests, String action) {
            this.namespace = namespace;
            this.writeRequests = writeRequests;
            this.action = action;
        }

        static Accessor of(Class<?> type) {
            return new Accessor(lookup(type, "getNamespace"), lookup(type, "getWriteRequests"),
                    actionOf(type));
        }

        /**
         * Finds a zero-argument getter method.
         *
         * <p>Tries public methods first, then walks declared methods up the hierarchy because
         * {@code AggregateOperation.getNamespace()} is package-private; using {@code getMethod}
         * alone would miss namespace metadata on all aggregation queries.
         */
        private static Method lookup(Class<?> type, String name) {
            try {
                Method m = type.getMethod(name);
                if (m.getParameterCount() == 0) {
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
                // Fall through to declared methods.
            }
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Method m = c.getDeclaredMethod(name);
                    if (m.getParameterCount() == 0) {
                        m.setAccessible(true);
                        return m;
                    }
                } catch (NoSuchMethodException ignored) {
                    // Continue searching superclasses.
                } catch (Throwable t) {
                    return null;   // Blocked by the module system; give up cleanly.
                }
            }
            return null;
        }

        /**
         * Converts an operation class name to an action label: {@code FindOperation} -> {@code find}.
         *
         * <p>Driver operation classes follow the {@code XxxOperation} convention; stripping the
         * suffix and lower-casing the initial character yields a readable action name. Falls back
         * to the raw simple name if the suffix is absent.
         */
        private static String actionOf(Class<?> type) {
            String simple = type.getSimpleName();
            if (simple.endsWith("Operation") && simple.length() > "Operation".length()) {
                simple = simple.substring(0, simple.length() - "Operation".length());
            }
            if (simple.isEmpty()) {
                return type.getSimpleName();
            }
            return Character.toLowerCase(simple.charAt(0)) + simple.substring(1);
        }
    }
}
