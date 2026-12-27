package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;

/**
 * JDBC probe: records SQL execution durations and tracks {@link java.sql.Connection} Control Objects.
 *
 * <p>Instruments concrete driver and connection-pool classes implementing {@code java.sql.Statement}
 * and {@code java.sql.Connection} execution and lifecycle methods.
 *
 * <p>Direct {@code Statement.execute*(String)} calls take the SQL string from parameter 0, while
 * {@code PreparedStatement} / {@code CallableStatement} executions attach the SQL string to the
 * statement instance during {@code Connection.prepareStatement} / {@code prepareCall} and look it
 * up on parameterless {@code execute*()} calls.
 */
final class JdbcProbe implements Probe, ProbeRegistry.PrefixHinted {

    static final int EVENT_QUERY = 0;
    static final int EVENT_UPDATE = 1;
    static final int EVENT_BATCH = 2;
    static final int EVENT_CONNECTION = 3;

    /** Cached reflective URL getter per concrete connection class. */
    private static final ClassValue<Method> URL_GETTERS = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            // Avoid getMetaData().getURL() because some drivers issue an actual database round trip.
            // Probe direct URL getters exposed on driver/pool connection classes instead.
            for (String name : new String[]{"getURL", "getUrl", "getConnectionURL"}) {
                try {
                    Method m = type.getMethod(name);
                    if (m.getParameterCount() == 0 && m.getReturnType() == String.class) {
                        m.setAccessible(true);
                        return m;
                    }
                } catch (Throwable ignored) {
                    // Try next getter name
                }
            }
            return null;
        }
    };

    @Override
    public String name() {
        return "jdbc";
    }

    @Override
    public String displayName() {
        return "JDBC";
    }

    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_SQL;
    }

    @Override
    public String[] classPrefixes() {
        // Common JDBC driver and connection-pool package prefixes.
        return new String[]{
                "com/mysql/", "org/postgresql/", "oracle/jdbc/", "com/microsoft/sqlserver/",
                "org/h2/", "org/sqlite/", "org/mariadb/", "com/zaxxer/hikari/",
                "org/apache/commons/dbcp", "com/alibaba/druid/",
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

    /**
     * Describe a tracked JDBC connection Control Object by its target database URL so leaked
     * connections identify which database pool/instance they belong to.
     */
    @Override
    public String describeControlObject(Object controlObject) {
        if (controlObject == null) {
            return null;
        }
        Method getter = URL_GETTERS.get(controlObject.getClass());
        if (getter == null) {
            return controlObject.getClass().getName();
        }
        try {
            Object url = getter.invoke(controlObject);
            return url instanceof String ? (String) url : controlObject.getClass().getName();
        } catch (Throwable t) {
            return controlObject.getClass().getName();
        }
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        // Abstract and native methods have no bytecode body to instrument.
        if ((access & 0x0400) != 0 || (access & 0x0100) != 0) {
            return null;
        }

        // ---- Control Objects: connection open and close ----
        //
        // Open registers the returned Connection on normal exit; close unregisters on method entry
        // so connections whose close() throws are not falsely flagged as leaked forever.
        if (descriptor.endsWith(")Ljava/sql/Connection;") && isConnectionFactory(methodName)) {
            // Capture the JDBC URL when parameter 0 is a String (e.g. Driver.connect(url, props)).
            int urlArg = descriptor.startsWith("(Ljava/lang/String;") ? 0 : -1;
            return new InterceptPlan(InterceptPlan.KIND_CONTROL_OPEN, EVENT_CONNECTION, urlArg);
        }
        if ("close".equals(methodName) && "()V".equals(descriptor)
                && looksLikeConnectionClass(internalClassName)) {
            return new InterceptPlan(InterceptPlan.KIND_CONTROL_CLOSE, EVENT_CONNECTION, -1);
        }

        // ---- Prepared statements: attach SQL text when the statement is created ----
        //
        // prepareStatement(sql) returns a PreparedStatement whose subsequent execute() call takes
        // no SQL argument; storing the SQL on the returned statement supplies the payload later.
        if (("prepareStatement".equals(methodName) || "prepareCall".equals(methodName))
                && descriptor.startsWith("(Ljava/lang/String;")
                && descriptor.endsWith("Statement;")) {
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_QUERY, 0, -1,
                    InterceptPlan.ATTACH_STORE);
        }

        // Restrict execute* interception to JDBC Statement implementation classes.
        // Without this check, broad driver prefixes (such as org/h2/) also match internal engine
        // classes like org.h2.command.Command.executeUpdate(), producing spurious empty events.
        if (!looksLikeStatementClass(internalClassName)) {
            return null;
        }

        switch (methodName) {
            case "executeQuery":
                return executePlan(descriptor, EVENT_QUERY);
            case "executeUpdate":
            case "executeLargeUpdate":
                return executePlan(descriptor, EVENT_UPDATE);
            case "execute":
                return executePlan(descriptor, EVENT_QUERY);
            case "executeBatch":
            case "executeLargeBatch":
                return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_BATCH, -1);
            default:
                return null;
        }
    }

    /**
     * Build an execution plan: direct {@code execute*(String)} reads SQL from parameter 0, while
     * parameterless {@code PreparedStatement.execute*()} looks up the SQL attached at preparation time.
     */
    private static InterceptPlan executePlan(String descriptor, int eventType) {
        if (descriptor.startsWith("(Ljava/lang/String;")) {
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, eventType, 0);
        }
        return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, eventType, -1, -1,
                InterceptPlan.ATTACH_LOOKUP);
    }

    /**
     * Heuristic check on the simple class name to avoid loading supertypes mid-transformation
     * (which can trigger reentrant class-loading deadlocks).
     */
    private static boolean looksLikeStatementClass(String internalClassName) {
        int slash = internalClassName.lastIndexOf('/');
        String simple = slash < 0 ? internalClassName : internalClassName.substring(slash + 1);
        return simple.contains("Statement");
    }

    /** Check whether {@code methodName} is a standard JDBC connection factory method. */
    private static boolean isConnectionFactory(String methodName) {
        return "connect".equals(methodName) || "getConnection".equals(methodName);
    }

    /**
     * Heuristic check on the simple class name for JDBC connection implementations without loading
     * supertypes during bytecode transformation.
     */
    private static boolean looksLikeConnectionClass(String internalClassName) {
        int slash = internalClassName.lastIndexOf('/');
        String simple = slash < 0 ? internalClassName : internalClassName.substring(slash + 1);
        return simple.endsWith("Connection") || simple.contains("Connection$");
    }
}
