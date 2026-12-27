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
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * Real HTTP server with a real database: embedded Tomcat exposing three endpoints, each issuing
 * distinct SQL statements.
 *
 * <p>This target validates <b>probe splitting</b>: probes should identify which endpoint is slow
 * and allow drilling down from an endpoint to the specific SQL statements it executes. The three
 * endpoints intentionally have different shapes:
 *
 * <ul>
 *   <li>{@code GET /orders/{id}} -- a cheap primary-key point lookup</li>
 *   <li>{@code GET /reports/top} -- a join-and-aggregate scan that is clearly the slowest</li>
 *   <li>{@code POST /orders/{id}} -- a single-row update</li>
 * </ul>
 *
 * <p>All three endpoints also query {@code users}, so that SQL statement appears under all three
 * endpoints -- making it easy to verify that per-endpoint splitting isolates attributions properly.
 */
public class WebShopDemo {

    private static Connection conn;

    public static void main(String[] args) throws Exception {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 100;
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 18761;

        conn = DriverManager.getConnection("jdbc:h2:mem:webshop;DB_CLOSE_DELAY=-1", "sa", "");
        seed();

        Tomcat tomcat = new Tomcat();
        tomcat.setPort(port);
        // Bind strictly to IPv4 loopback to avoid dual-stack listener mismatches.
        tomcat.setHostname("127.0.0.1");
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        tomcat.setBaseDir(Files.createTempDirectory("vlx-webshop").toString());

        var ctx = tomcat.addContext("", null);
        Tomcat.addServlet(ctx, "orders", new OrderServlet());
        ctx.addServletMappingDecoded("/orders/*", "orders");
        Tomcat.addServlet(ctx, "reports", new ReportServlet());
        ctx.addServletMappingDecoded("/reports/*", "reports");

        tomcat.start();
        System.out.println("Tomcat started on 127.0.0.1:" + port);

        // Drive self-requests with deliberately different invocation counts across endpoints
        // so sorting by count differs from sorting by duration.
        String base = "http://127.0.0.1:" + port;
        long t0 = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            call(base + "/orders/" + (i % 500), "GET");
            call(base + "/orders/" + (i % 500), "GET");
            call(base + "/orders/" + (i % 500), "POST");
            if (i % 5 == 0) {
                call(base + "/reports/top", "GET");
            }
        }
        long elapsed = System.nanoTime() - t0;
        System.out.printf("Completed %d rounds (%d requests total) in %.1f ms%n",
                rounds, rounds * 3 + rounds / 5, elapsed / 1e6);

        tomcat.stop();
        tomcat.destroy();
        conn.close();
    }

    private static void seed() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.execute("create table users(id int primary key, name varchar(64), city varchar(64))");
            st.execute("create table orders(id int primary key, user_id int, amount int)");
            for (int i = 0; i < 500; i++) {
                st.executeUpdate("insert into users values(" + i + ", 'name" + i + "', 'city"
                        + (i % 7) + "')");
                st.executeUpdate("insert into orders values(" + i + ", " + i + ", "
                        + (i * 13 % 997) + ")");
            }
        }
    }

    private static void call(String url, String method) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setDoOutput("POST".equals(method));
        if ("POST".equals(method)) {
            c.getOutputStream().close();
        }
        try (InputStream in = c.getInputStream()) {
            while (in.read() >= 0) {
                // Drain response body so the connection can be returned to the pool.
            }
        } catch (IOException e) {
            // Endpoint errors are a realistic condition and should not abort the target.
        }
        c.disconnect();
    }

    /** Cheap point lookup (GET) and single-row update (POST), both sharing the user lookup. */
    public static class OrderServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            int id = idOf(req);
            try (Statement st = conn.createStatement()) {
                try (ResultSet rs = st.executeQuery(
                        "select amount from orders where id = " + id)) {
                    while (rs.next()) {
                        rs.getInt(1);
                    }
                }
                lookupUser(st, id);
            } catch (Exception e) {
                throw new IOException(e);
            }
            resp.getWriter().write("ok");
        }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            int id = idOf(req);
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("update orders set amount = amount + 1 where id = " + id);
                lookupUser(st, id);
            } catch (Exception e) {
                throw new IOException(e);
            }
            resp.getWriter().write("ok");
        }

        private static int idOf(HttpServletRequest req) {
            String path = req.getPathInfo();
            if (path == null || path.length() < 2) {
                return 0;
            }
            try {
                return Integer.parseInt(path.substring(1));
            } catch (NumberFormatException e) {
                return 0;
            }
        }
    }

    /** Full join and aggregation query, noticeably slower than the order endpoints. */
    public static class ReportServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            try (Statement st = conn.createStatement()) {
                try (ResultSet rs = st.executeQuery(
                        "select u.city, count(*), sum(o.amount) from users u "
                        + "join orders o on o.user_id = u.id group by u.city order by 3 desc")) {
                    while (rs.next()) {
                        rs.getInt(2);
                    }
                }
                lookupUser(st, 1);
            } catch (Exception e) {
                throw new IOException(e);
            }
            resp.getWriter().write("ok");
        }
    }

    /** Shared by all three endpoints to verify that per-endpoint SQL drill-down splits cleanly. */
    private static void lookupUser(Statement st, int id) throws Exception {
        try (ResultSet rs = st.executeQuery("select name from users where id = " + id)) {
            while (rs.next()) {
                rs.getString(1);
            }
        }
    }
}
