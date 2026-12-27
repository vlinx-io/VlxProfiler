import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Synchronous Cassandra probe target: prepares two statements, then executes
 * inserts, point lookups, and updates against a live Cassandra instance.
 *
 * <p>The three operation types use distinct call counts so per-template grouping
 * can be verified unambiguously.
 *
 * <p>Verifiers also assert that <b>measured durations reflect true network round
 * trips</b>. Because the DataStax driver executes synchronously by dispatching an
 * async request and waiting on its {@code CompletionStage}, hooking only dispatch
 * would yield matching counts with sub-microsecond timings; a duration floor
 * catches that mistake.
 *
 * <p>Point lookups deliberately inline literal UUIDs into CQL strings without bind
 * parameters so CQL normalization is verified to collapse all 150 distinct queries
 * into a single template group.
 *
 * <p>Counts and statement templates are exposed as constants for reflection-based
 * verification.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... -javaagent:dist/vlx-agent.jar=probes=cassandra \
 *        -cp java-driver-core.jar:...:classes CassandraDemo [port]
 * </pre>
 */
public class CassandraDemo {

    /** Container CQL port (non-default port instead of 9042). */
    public static final int PORT = 19875;

    public static final String KEYSPACE = "vlxshop";
    public static final String TABLE = "orders";

    /** Number of prepared insert statements. */
    public static final int INSERT_COUNT = 200;
    /** Number of point lookups with literal UUIDs. */
    public static final int FIND_COUNT = 150;
    /** Number of prepared update statements. */
    public static final int UPDATE_COUNT = 60;
    /** Number of prepare calls (insert and update). */
    public static final int PREPARE_COUNT = 2;

    /** Insert CQL statement (already parameterized; unchanged by normalization). */
    public static final String INSERT_CQL =
            "insert into vlxshop.orders (id, city, amount) values (?, ?, ?)";
    /** Update CQL statement (already parameterized). */
    public static final String UPDATE_CQL =
            "update vlxshop.orders set amount = ? where id = ?";
    /** Expected normalized template for point lookups containing literal UUIDs. */
    public static final String FIND_TEMPLATE =
            "select city, amount from vlxshop.orders where id = ?";

    /** Maximum retry window while waiting for Cassandra to become ready. */
    private static final int CONNECT_TIMEOUT_SECONDS = 150;

    private static SimpleStatement ddl(String cql) {
        return SimpleStatement.newInstance(cql).setTimeout(Duration.ofSeconds(60));
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;

        try (CqlSession session = connect(port)) {
            // Schema DDL waits for schema agreement and can exceed the 2s default timeout under load.
            session.execute(ddl("create keyspace if not exists " + KEYSPACE
                    + " with replication = {'class': 'SimpleStrategy', "
                    + "'replication_factor': 1}"));
            session.execute(ddl("drop table if exists " + KEYSPACE + "." + TABLE));
            session.execute(ddl("create table " + KEYSPACE + "." + TABLE
                    + " (id uuid primary key, city text, amount int)"));

            PreparedStatement insert = session.prepare(INSERT_CQL);
            PreparedStatement update = session.prepare(UPDATE_CQL);

            List<UUID> ids = new ArrayList<>(INSERT_COUNT);
            long t0 = System.nanoTime();

            for (int i = 0; i < INSERT_COUNT; i++) {
                UUID id = UUID.randomUUID();
                ids.add(id);
                BoundStatement bound = insert.bind(id, "city-" + (i % 7), i * 13 % 997);
                session.execute(bound);
            }

            long touched = 0;
            for (int i = 0; i < FIND_COUNT; i++) {
                // Inline the primary-key UUID literally so 150 distinct CQL strings must
                // normalize into a single template group.
                String cql = "select city, amount from " + KEYSPACE + "." + TABLE
                        + " where id = " + ids.get(i % ids.size());
                for (Row row : session.execute(SimpleStatement.newInstance(cql))) {
                    touched += row.getInt("amount");
                }
            }

            for (int i = 0; i < UPDATE_COUNT; i++) {
                session.execute(update.bind(i, ids.get(i % ids.size())));
            }

            long elapsed = System.nanoTime() - t0;
            int total = INSERT_COUNT + FIND_COUNT + UPDATE_COUNT;
            System.out.printf("Done: %d queries (insert=%d, find=%d, update=%d), prepare=%d, "
                            + "amountSum=%d, elapsed=%.1f ms, avg=%.0f us/query%n",
                    total, INSERT_COUNT, FIND_COUNT, UPDATE_COUNT, PREPARE_COUNT,
                    touched, elapsed / 1e6, elapsed / 1000.0 / total);
        }
    }

    /**
     * Retries until a CQL session can be established.
     *
     * <p>Cassandra containers often open the TCP port before CQL readiness, causing
     * early connection attempts to throw {@code AllNodesFailedException}.
     */
    private static CqlSession connect(int port) throws InterruptedException {
        long deadline = System.nanoTime() + CONNECT_TIMEOUT_SECONDS * 1_000_000_000L;
        RuntimeException last = null;
        while (System.nanoTime() < deadline) {
            try {
                return CqlSession.builder()
                        .addContactPoint(new InetSocketAddress("127.0.0.1", port))
                        .withLocalDatacenter("datacenter1")
                        .build();
            } catch (RuntimeException e) {
                last = e;
                Thread.sleep(2000);
            }
        }
        throw last == null ? new IllegalStateException("Unable to connect to 127.0.0.1:" + port) : last;
    }
}
