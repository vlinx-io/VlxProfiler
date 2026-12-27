package io.vlx.bench;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Middleware-intensive workload: repeatedly executes SQL queries of the same shape against an
 * in-memory database.
 *
 * <p>This workload exists to give probes a measurable execution path. None of the original five
 * workloads (CPU, allocation, I/O, lock, threads) issue SQL statements, so JDBC probes never fire
 * on them and always show zero overhead, leaving performance regressions in probe instrumentation
 * undetected by benchmark gates.
 *
 * <p>Key design choices:
 *
 * <ul>
 *   <li><b>In-memory H2 database, no disk I/O.</b> We want to measure the cost of intercepting a
 *       call in a probe, not database storage speed. Disk jitter would drown out probe overhead.
 *   <li><b>One operation equals one SQL query.</b> Each intercepted statement records one probe
 *       event, giving a 1:1 mapping between per-operation latency delta and per-event probe cost.
 *   <li><b>Inline SQL literals rather than parameter placeholders.</b> Literal queries have
 *       distinct SQL strings per call, forcing the probe to normalize each query into a template
 *       for grouping. That path is more expensive than prepared placeholders, and benchmark gates
 *       should guard the expensive path.
 *   <li><b>Cheapest possible primary-key point lookup.</b> The slower the query itself, the
 *       smaller the sub-microsecond probe cost looks in relative terms and the easier it hides in
 *       noise. A primary-key lookup takes only a few microseconds, making the cost of capturing a
 *       32-frame stack trace clearly measurable.
 * </ul>
 */
public final class JdbcWorkload implements Workload {

    /** Number of rows in the table: large enough to exercise primary-key indexing, small enough to stay purely in memory. */
    private static final int ROWS = 500;

    private Connection conn;
    private Statement statement;
    private long cursor = 1;
    private final Histogram latency = new Histogram();

    @Override
    public String name() {
        return "jdbc";
    }

    @Override
    public void setup(Options options) throws SQLException {
        // Give each process an isolated database name so concurrent runs on the same machine never share tables.
        conn = DriverManager.getConnection(
                "jdbc:h2:mem:vlxbench" + ProcessHandle.current().pid(), "sa", "");
        try (Statement st = conn.createStatement()) {
            st.execute("create table users(id int primary key, name varchar(64), city varchar(64))");
            for (int i = 0; i < ROWS; i++) {
                st.executeUpdate("insert into users values(" + i + ", 'name" + i
                        + "', 'city" + (i % 7) + "')");
            }
        }
        // Close the one-off DDL/seed statement after setup and reuse a single Statement during measurement:
        // creating and closing a Statement on every op would measure object churn rather than SQL execution.
        statement = conn.createStatement();
    }

    @Override
    public long run(long ops) throws SQLException {
        long sum = 0;
        long c = cursor;
        for (long i = 0; i < ops; i++) {
            // Large-stride LCG generates a pseudo-random yet reproducible key sequence so queries do not hit the same row.
            c = c * 6364136223846793005L + 1442695040888963407L;
            int id = (int) Math.floorMod(c >>> 20, ROWS);

            long t0 = System.nanoTime();
            try (ResultSet rs = statement.executeQuery(
                    "select name from users where id = " + id)) {
                while (rs.next()) sum += rs.getString(1).length();
            }
            latency.record(System.nanoTime() - t0);
        }
        cursor = c;
        return sum;
    }

    @Override
    public void teardown() throws SQLException {
        if (statement != null) statement.close();
        if (conn != null) conn.close();
    }

    @Override
    public Histogram opLatency() {
        return latency;
    }

    @Override
    public long bytesPerOp() {
        return 0;
    }

    @Override
    public String description() {
        return "Single-threaded primary-key point lookups on in-memory H2; one op = one literal SELECT = one probe event";
    }
}
