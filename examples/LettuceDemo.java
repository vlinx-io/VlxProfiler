import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;

/**
 * Target workload connecting to a real Redis server via Lettuce's <b>synchronous</b> API.
 *
 * <p>Pairs with {@code RedisDemo} (which uses Jedis). The two clients have very different
 * interception points: Jedis writes commands to a buffer and blocks on reply reads, whereas
 * Lettuce is asynchronous internally and its synchronous API blocks on
 * {@code Futures.awaitOrCancel}. Both code paths require dedicated verification targets.
 *
 * <p><b>Exercises the synchronous API only.</b> Pure async usage (handling {@code RedisFuture}
 * callbacks across threads) requires cross-thread Request Tracing correlation rather than a
 * single-thread synchronous duration probe.
 *
 * <p>Operation counts are exposed as public constants for automated verification.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:... -javaagent:dist/vlx-agent.jar=probes=redis \
 *        -cp lettuce.jar:netty-*.jar:reactor-core.jar:classes LettuceDemo [redisUri]
 * </pre>
 */
public class LettuceDemo {

    /** Number of SET commands to execute. */
    public static final int SET_COUNT = 200;
    /** Number of GET commands to execute (first 200 hit, remaining 100 miss—both are real round-trips). */
    public static final int GET_COUNT = 300;

    public static void main(String[] args) {
        String uri = args.length > 0 ? args[0] : "redis://127.0.0.1:18781";

        RedisClient client = RedisClient.create(uri);
        try (StatefulRedisConnection<String, String> conn = client.connect()) {
            RedisCommands<String, String> commands = conn.sync();

            long t0 = System.nanoTime();
            for (int i = 0; i < SET_COUNT; i++) {
                commands.set("lettuce:user:" + i, "name-" + i);
            }
            long hits = 0;
            for (int i = 0; i < GET_COUNT; i++) {
                if (commands.get("lettuce:user:" + i) != null) {
                    hits++;
                }
            }
            long elapsed = System.nanoTime() - t0;
            int total = SET_COUNT + GET_COUNT;
            System.out.printf("Done: SET=%d, GET=%d, hits=%d, elapsed=%.1f ms (%.1f us/op)%n",
                    SET_COUNT, GET_COUNT, hits, elapsed / 1e6, elapsed / 1000.0 / total);
        } finally {
            client.shutdown();
        }
    }
}
