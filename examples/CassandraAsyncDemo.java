import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.AsyncResultSet;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

/**
 * Asynchronous Cassandra probe target: issues requests via {@code executeAsync()}
 * and awaits their completion.
 *
 * <p>Verifies asynchronous start/completion pairing where <b>request dispatch and
 * completion occur in different method calls</b>. {@code executeAsync()} hands the
 * request to the driver and returns a {@code CompletionStage} in a few microseconds,
 * while the actual network round trip completes on a driver I/O thread. If a probe
 * only timed the dispatch call, event counts would match but durations would be
 * orders of magnitude too small; verifiers therefore enforce a duration floor.
 *
 * <p><b>Requests are dispatched in a full batch before awaiting any result.</b>
 * Keeping dozens of requests concurrently in flight exposes pairing bugs if a
 * reused object (such as a session or connection) is mistakenly used as the
 * correlation key—something sequential fire-and-wait calls would hide.
 *
 * <p>A batch of synchronous {@code execute()} calls is also included. Because the
 * DataStax driver implements synchronous {@code execute()} on top of its internal
 * async path, recording both layers would double-count synchronous queries; this
 * demo verifies that sync calls appear only as sync events and never inflate async
 * counts.
 *
 * <p>Point lookups deliberately inline literal UUIDs into CQL strings without bind
 * parameters to verify CQL normalization collapses all distinct UUID queries into
 * one template group.
 *
 * <p>Counts and statement templates are exposed as constants so verifiers can read
 * them via reflection.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... \
 *        -javaagent:dist/vlx-agent.jar=probes=cassandra \
 *        -cp java-driver-core.jar:...:classes CassandraAsyncDemo [port]
 * </pre>
 */
public class CassandraAsyncDemo {

    /** Container CQL port (non-default port instead of 9042). */
    public static final int PORT = 18842;

    public static final String KEYSPACE = "vlxasync";
    public static final String TABLE = "orders";

    /** Number of asynchronous prepared inserts. */
    public static final int ASYNC_INSERT_COUNT = 120;
    /** Number of asynchronous point lookups using literal UUIDs. */
    public static final int ASYNC_FIND_COUNT = 45;
    /** Total async requests (verified against async.issued and async.paired). */
    public static final int ASYNC_COUNT = ASYNC_INSERT_COUNT + ASYNC_FIND_COUNT;

    /** Number of synchronous inserts (verifies sync calls are not double-counted as async). */
    public static final int SYNC_INSERT_COUNT = 20;

    /** Number of prepare calls (only the insert statement is prepared). */
    public static final int PREPARE_COUNT = 1;

    /** Insert CQL statement (already parameterized; unchanged by normalization). */
    public static final String INSERT_CQL =
            "insert into vlxasync.orders (id, city, amount) values (?, ?, ?)";
    /** Expected normalized template for point lookups containing literal UUIDs. */
    public static final String FIND_TEMPLATE =
            "select city, amount from vlxasync.orders where id = ?";

    /** Maximum retry window while waiting for Cassandra to accept CQL and DDL. */
    private static final int CONNECT_TIMEOUT_SECONDS = 150;

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;

        try (CqlSession session = connectAndPrepareSchema(port)) {
            PreparedStatement insert = session.prepare(INSERT_CQL);

            List<UUID> ids = new ArrayList<>(ASYNC_INSERT_COUNT);
            long t0 = System.nanoTime();

            // Dispatch all inserts first, then await them so dozens are concurrently in flight.
            List<CompletionStage<AsyncResultSet>> inFlight =
                    new ArrayList<>(ASYNC_INSERT_COUNT);
            for (int i = 0; i < ASYNC_INSERT_COUNT; i++) {
                UUID id = UUID.randomUUID();
                ids.add(id);
                inFlight.add(session.executeAsync(
                        insert.bind(id, "city-" + (i % 7), i * 13 % 997)));
            }
            for (CompletionStage<AsyncResultSet> stage : inFlight) {
                stage.toCompletableFuture().join();
            }

            // Issue async point lookups with literal UUIDs to verify CQL normalization.
            List<CompletionStage<AsyncResultSet>> finds = new ArrayList<>(ASYNC_FIND_COUNT);
            for (int i = 0; i < ASYNC_FIND_COUNT; i++) {
                String cql = "select city, amount from " + KEYSPACE + "." + TABLE
                        + " where id = " + ids.get(i % ids.size());
                finds.add(session.executeAsync(SimpleStatement.newInstance(cql)));
            }
            long touched = 0;
            for (CompletionStage<AsyncResultSet> stage : finds) {
                for (Row row : stage.toCompletableFuture().join().currentPage()) {
                    touched += row.getInt("amount");
                }
            }

            // Synchronous batch: verifies ordinary sync queries are not double-counted as async.
            for (int i = 0; i < SYNC_INSERT_COUNT; i++) {
                session.execute(insert.bind(UUID.randomUUID(), "sync-" + i, i));
            }

            long elapsed = System.nanoTime() - t0;
            System.out.printf("Done: async=%d (insert=%d, find=%d), sync=%d, "
                            + "prepare=%d, amountSum=%d, elapsed=%.1f ms, "
                            + "avg=%.0f us/async%n",
                    ASYNC_COUNT, ASYNC_INSERT_COUNT, ASYNC_FIND_COUNT, SYNC_INSERT_COUNT,
                    PREPARE_COUNT, touched, elapsed / 1e6,
                    elapsed / 1000.0 / ASYNC_COUNT);
        }
    }

    /**
     * Retries until both CQL session creation and schema DDL succeed.
     *
     * <p><b>Session creation and DDL share the same retry loop.</b> During
     * Cassandra startup there is a window where the CQL port accepts sessions but
     * schema metadata is not yet ready, causing the first {@code create keyspace}
     * to fail. Closing and recreating the session on any failure prevents spurious
     * startup flakes unrelated to the probe.
     */
    private static CqlSession connectAndPrepareSchema(int port) throws InterruptedException {
        long deadline = System.nanoTime() + CONNECT_TIMEOUT_SECONDS * 1_000_000_000L;
        RuntimeException last = null;
        while (System.nanoTime() < deadline) {
            CqlSession session = null;
            try {
                session = CqlSession.builder()
                        .addContactPoint(new InetSocketAddress("127.0.0.1", port))
                        .withLocalDatacenter("datacenter1")
                        .build();
                session.execute("create keyspace if not exists " + KEYSPACE
                        + " with replication = {'class': 'SimpleStrategy', "
                        + "'replication_factor': 1}");
                session.execute("drop table if exists " + KEYSPACE + "." + TABLE);
                session.execute("create table " + KEYSPACE + "." + TABLE
                        + " (id uuid primary key, city text, amount int)");
                return session;
            } catch (RuntimeException e) {
                last = e;
                if (session != null) {
                    try {
                        session.close();
                    } catch (RuntimeException ignored) {
                        // Discard close failures for an aborted startup attempt.
                    }
                }
                Thread.sleep(2000);
            }
        }
        throw last == null ? new IllegalStateException("Unable to connect to 127.0.0.1:" + port) : last;
    }
}
