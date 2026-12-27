import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;

import org.bson.Document;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Live MongoDB probe demo workload executing distinct counts of find, insert, update, and
 * aggregate operations.
 *
 * <p>Operation counts are intentionally distinct so per-operation grouping counts can be verified
 * unambiguously (equal counts would mask misattribution such as counting updates under inserts).
 *
 * <p>Measured latencies must reflect real database round-trips rather than object construction
 * overhead. Because {@code MongoCollection.find(...)} returns a lazy iterable whose query is only
 * dispatched during iteration, intercepting the wrong point would measure only a few hundred
 * nanoseconds of iterator creation. Every query here iterates through its full result set so
 * average durations reflect actual network/database execution time.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... -javaagent:dist/vlx-agent.jar=probes=mongodb \
 *        -cp mongo-driver.jar:...:classes MongoDemo [connection-uri]
 * </pre>
 */
public class MongoDemo {

    public static final String DATABASE = "vlxshop";
    public static final String COLLECTION = "orders";

    /** Number of seed documents inserted via a single insertMany operation. */
    public static final int SEED_DOCS = 1000;

    /** Number of point-lookup find operations. */
    public static final int FIND_COUNT = 300;
    /** Number of single-document insertOne operations. */
    public static final int INSERT_COUNT = 120;
    /** Number of updateOne operations. */
    public static final int UPDATE_COUNT = 70;
    /** Number of aggregate pipeline operations. */
    public static final int AGGREGATE_COUNT = 40;

    public static void main(String[] args) {
        String uri = args.length > 0 ? args[0] : "mongodb://127.0.0.1:18782";

        try (MongoClient client = MongoClients.create(uri)) {
            MongoDatabase db = client.getDatabase(DATABASE);
            MongoCollection<Document> orders = db.getCollection(COLLECTION);
            orders.drop();

            List<Document> seed = new ArrayList<>(SEED_DOCS);
            for (int i = 0; i < SEED_DOCS; i++) {
                seed.add(new Document("orderId", i)
                        .append("city", "city-" + (i % 7))
                        .append("amount", i * 13 % 997));
            }
            orders.insertMany(seed);

            long t0 = System.nanoTime();
            long touched = 0;

            for (int i = 0; i < FIND_COUNT; i++) {
                // Exhaust the iterable; calling find() alone is lazy and sends no query.
                for (Document doc : orders.find(Filters.eq("orderId", i % SEED_DOCS))) {
                    touched += doc.getInteger("amount", 0);
                }
            }
            for (int i = 0; i < INSERT_COUNT; i++) {
                orders.insertOne(new Document("orderId", SEED_DOCS + i)
                        .append("city", "city-new")
                        .append("amount", i));
                touched++;
            }
            for (int i = 0; i < UPDATE_COUNT; i++) {
                orders.updateOne(Filters.eq("orderId", i), Updates.inc("amount", 1));
                touched++;
            }
            for (int i = 0; i < AGGREGATE_COUNT; i++) {
                for (Document doc : orders.aggregate(Arrays.asList(
                        new Document("$group", new Document("_id", "$city")
                                .append("total", new Document("$sum", "$amount"))),
                        new Document("$sort", new Document("total", -1))))) {
                    touched += doc.getInteger("total", 0);
                }
            }

            long elapsed = System.nanoTime() - t0;
            int total = FIND_COUNT + INSERT_COUNT + UPDATE_COUNT + AGGREGATE_COUNT;
            System.out.printf("Done: %d ops (find %d, insert %d, update %d, aggregate %d), "
                            + "touched=%d, elapsed=%.1f ms, avg=%.0f us/op%n",
                    total, FIND_COUNT, INSERT_COUNT, UPDATE_COUNT, AGGREGATE_COUNT,
                    touched, elapsed / 1e6, elapsed / 1000.0 / total);
        }
    }
}
