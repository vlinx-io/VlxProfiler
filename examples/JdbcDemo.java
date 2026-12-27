import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * Database target workload: uses an in-memory H2 database to execute several SQL patterns.
 *
 * <p>Verifies the complete JDBC probe pipeline—from bytecode instrumentation to the native
 * event table, the snapshot {@code PROBE_EVENTS} section, and the UI.
 *
 * <p>Usage:
 * <pre>
 *   java -agentpath:dist/libvlxagent.dylib=... -javaagent:dist/vlx-agent.jar \
 *        -cp h2.jar:classes JdbcDemo [rounds]
 * </pre>
 */
public class JdbcDemo {

    public static void main(String[] args) throws Exception {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 200;

        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:demo", "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("create table users(id int primary key, name varchar(64), city varchar(64))");
                st.execute("create table orders(id int primary key, user_id int, amount int)");
                for (int i = 0; i < 500; i++) {
                    st.executeUpdate("insert into users values(" + i + ", 'name" + i + "', 'city"
                            + (i % 7) + "')");
                    st.executeUpdate("insert into orders values(" + i + ", " + (i % 500) + ", "
                            + (i * 13 % 997) + ")");
                }
            }

            long rows = 0;
            // Warm up JIT before timing so measurements reflect compiled execution.
            long t0 = 0;
            for (int round = -rounds / 4; round < rounds; round++) {
                if (round == 0) t0 = System.nanoTime();
                try (Statement st = conn.createStatement()) {
                    // Cheap primary-key lookup.
                    try (ResultSet rs = st.executeQuery("select name from users where id = 42")) {
                        while (rs.next()) rows += rs.getString(1).length();
                    }
                    // More expensive join + aggregation query.
                    try (ResultSet rs = st.executeQuery(
                            "select u.city, count(*), sum(o.amount) from users u "
                            + "join orders o on o.user_id = u.id group by u.city order by 3 desc")) {
                        while (rs.next()) rows += rs.getInt(2);
                    }
                    // Update statement.
                    st.executeUpdate("update orders set amount = amount + 1 where id = "
                            + (round % 500));
                    // Intentionally failing query to verify exception-path recording.
                    try {
                        st.executeQuery("select * from non_existent_table");
                    } catch (Exception expected) {
                        // Expected failure.
                    }
                }
            }
            long elapsed = System.nanoTime() - t0;
            System.out.printf("Done: %d rounds, rows checksum=%d, timed=%.1f ms (%.1f us/round)%n",
                    rounds, rows, elapsed / 1e6, elapsed / 1000.0 / rounds);
        }
    }
}
