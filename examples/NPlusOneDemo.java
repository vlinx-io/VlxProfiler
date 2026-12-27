import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.startup.Tomcat;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * N+1 query detection demo workload with known ground truth declared in public constants.
 *
 * <p>Two endpoints are exposed: one exhibits an N+1 query pattern and one does not, and the
 * <b>non-N+1 endpoint executes more total SQL queries overall</b>. N+1 detection must identify
 * repeated execution of a SQL template within a single HTTP request rather than simply ranking by
 * global query count; a naive count-based detector would falsely flag the innocent endpoint first.
 *
 * <ul>
 *   <li>{@code GET /orders/{id}}: issues 1 SQL query per request, called {@link #INNOCENT_REQUESTS}
 *       times ({@value #INNOCENT_REQUESTS} queries total). Must never be flagged as N+1.
 *   <li>{@code GET /report}: fetches an order list once, then queries the user table <b>once per
 *       row</b> ({@link #EXPECTED_N_PLUS_ONE} queries per request), called
 *       {@link #NPLUSONE_REQUESTS} times. This per-row user lookup is the expected N+1 finding.
 * </ul>
 *
 * <p>Expected result for the snapshot: the N+1 analyzer reports {@link #EXPECTED_CONCLUSIONS}
 * finding, with a maximum per-request execution count of exactly {@link #EXPECTED_N_PLUS_ONE}.
 *
 * <p>The initial order-list query inside {@code /report} executes only once per request and must
 * not be flagged, verifying that repetition is tracked per SQL template rather than as total SQL
 * count per request.
 *
 * <p>Requires both JDBC and HTTP probes ({@code probes=jdbc:http}) so HTTP request boundaries
 * group the child SQL queries.
 *
 * <p>Usage: {@code java NPlusOneDemo [port]}
 */
public class NPlusOneDemo {

    /** Per-row user lookups issued inside a single /report request (the N in N+1). */
    public static final int EXPECTED_N_PLUS_ONE = 50;

    /** Number of /report requests to issue. */
    public static final int NPLUSONE_REQUESTS = 4;

    /**
     * Number of single-query /orders/{id} requests. Intentionally larger than
     * {@code EXPECTED_N_PLUS_ONE * NPLUSONE_REQUESTS} so the innocent SQL has the highest global
     * execution count.
     */
    public static final int INNOCENT_REQUESTS = 300;

    /** Expected number of N+1 findings reported across the entire snapshot. */
    public static final int EXPECTED_CONCLUSIONS = 1;

    /** Number of seeded order rows (must be at least EXPECTED_N_PLUS_ONE). */
    public static final int ORDER_ROWS = 60;

    private static Connection conn;

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 18930;

        conn = DriverManager.getConnection("jdbc:h2:mem:nplusone;DB_CLOSE_DELAY=-1", "sa", "");
        seed();

        Tomcat tomcat = new Tomcat();
        tomcat.setPort(port);
        // Bind strictly to IPv4 loopback to avoid dual-stack resolution mismatches.
        tomcat.setHostname("127.0.0.1");
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        tomcat.setBaseDir(Files.createTempDirectory("vlx-nplusone").toString());

        var ctx = tomcat.addContext("", null);
        Tomcat.addServlet(ctx, "orders", new OrderServlet());
        ctx.addServletMappingDecoded("/orders/*", "orders");
        Tomcat.addServlet(ctx, "report", new ReportServlet());
        ctx.addServletMappingDecoded("/report", "report");

        tomcat.start();
        System.out.println("pid=" + ProcessHandle.current().pid());
        System.out.println("Tomcat listening on 127.0.0.1:" + port);
        System.out.println("Expected result: " + EXPECTED_CONCLUSIONS + " N+1 finding(s), "
                + "with " + EXPECTED_N_PLUS_ONE + " executions per request");

        String base = "http://127.0.0.1:" + port;
        // Run the innocent endpoint first; its higher global SQL count tests per-request grouping.
        for (int i = 0; i < INNOCENT_REQUESTS; i++) {
            get(base + "/orders/" + (i % ORDER_ROWS + 1));
        }
        for (int i = 0; i < NPLUSONE_REQUESTS; i++) {
            get(base + "/report");
        }

        System.out.println("Done: " + INNOCENT_REQUESTS + " point lookups ("
                + INNOCENT_REQUESTS + " SQL), " + NPLUSONE_REQUESTS + " reports ("
                + (NPLUSONE_REQUESTS * (EXPECTED_N_PLUS_ONE + 1)) + " SQL)");
        tomcat.stop();
        tomcat.destroy();
    }

    private static void seed() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.execute("create table users(id int primary key, name varchar(64))");
            st.execute("create table orders(id int primary key, user_id int, amount int)");
            for (int i = 1; i <= ORDER_ROWS; i++) {
                st.execute("insert into users values(" + i + ", 'user-" + i + "')");
                st.execute("insert into orders values(" + i + ", " + i + ", " + (i * 7) + ")");
            }
        }
    }

    /** Point lookup servlet: 1 SQL query per request (non-N+1 baseline). */
    public static class OrderServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String path = req.getPathInfo() == null ? "/1" : req.getPathInfo();
            int id;
            try {
                id = Integer.parseInt(path.substring(1));
            } catch (NumberFormatException e) {
                id = 1;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "select amount from orders where id = ?")) {
                ps.setInt(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    resp.getWriter().write(rs.next() ? String.valueOf(rs.getInt(1)) : "0");
                }
            } catch (Exception e) {
                throw new IOException(e);
            }
        }
    }

    /**
     * Report servlet: fetches the order list, then queries the user table once per row (classic
     * N+1 pattern, commonly introduced invisibly by ORM lazy loading).
     */
    public static class ReportServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            try {
                // Query 1: fetch order list (executes once per request; must not be flagged).
                List<Integer> userIds = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(
                        "select user_id from orders where amount > ? order by id");
                     ResultSet rs = query(ps)) {
                    while (rs.next() && userIds.size() < EXPECTED_N_PLUS_ONE) {
                        userIds.add(rs.getInt(1));
                    }
                }
                // Next N queries: per-row user lookup (expected N+1 finding).
                long total = 0;
                for (int userId : userIds) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "select name from users where id = ?")) {
                        ps.setInt(1, userId);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                total += rs.getString(1).length();
                            }
                        }
                    }
                }
                resp.getWriter().write(userIds.size() + ":" + total);
            } catch (Exception e) {
                throw new IOException(e);
            }
        }

        private static ResultSet query(PreparedStatement ps) throws Exception {
            ps.setInt(1, 0);
            return ps.executeQuery();
        }
    }

    private static void get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(30000);
        try (InputStream in = c.getInputStream()) {
            while (in.read() >= 0) {
                // Drain response body; only server-side work matters here.
            }
        }
        c.disconnect();
    }
}
