import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Target workload that intentionally leaks several JDBC connections.
 *
 * <p>Verifies Control Objects tracking: the probe must report how many connections remain
 * unclosed at the end of recording and which call stack opened them.
 *
 * <p>Mixes three connection lifecycle patterns to verify accurate classification:
 *
 * <ul>
 *   <li>Properly opened and closed connections (the majority) — must not be reported as leaks.</li>
 *   <li>Connections opened in {@link #leakOne} and kept alive without closing — must be reported
 *       with a stack trace pointing to {@code leakOne}.</li>
 *   <li>Connections opened without closing and then dereferenced ({@link #abandonOne}) — must
 *       still be reported as leaks even after becoming eligible for GC, without the profiler
 *       strongly pinning the connection object and causing a leak itself.</li>
 * </ul>
 */
public class LeakDemo {

    private static final String URL = "jdbc:h2:mem:leak;DB_CLOSE_DELAY=-1";

    /** Retained connections modeling the common leak pattern of storing resources in a collection. */
    private static final List<Connection> HELD = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        int good = args.length > 0 ? Integer.parseInt(args[0]) : 40;
        int leaked = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int abandoned = args.length > 2 ? Integer.parseInt(args[2]) : 2;

        try (Connection setup = DriverManager.getConnection(URL, "sa", "");
             Statement st = setup.createStatement()) {
            st.execute("create table t(id int primary key, name varchar(32))");
            for (int i = 0; i < 100; i++) {
                st.executeUpdate("insert into t values(" + i + ", 'n" + i + "')");
            }
        }

        for (int i = 0; i < good; i++) {
            useProperly(i);
        }
        for (int i = 0; i < leaked; i++) {
            leakOne(i);
        }
        for (int i = 0; i < abandoned; i++) {
            abandonOne(i);
        }

        // Encourage GC to collect abandoned connections and verify they are still reported as leaks.
        System.gc();
        Thread.sleep(300);

        System.out.printf("Done: closed=%d, held=%d, abandoned=%d (expected leaks=%d)%n",
                good, leaked, abandoned, leaked + abandoned);
    }

    /** Properly opens and closes a connection; must not appear in leak reports. */
    private static void useProperly(int i) throws Exception {
        try (Connection conn = DriverManager.getConnection(URL, "sa", "");
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("select name from t where id = " + i)) {
            while (rs.next()) {
                rs.getString(1);
            }
        }
    }

    /** Opens a connection and stores it in a static list without closing it. */
    private static void leakOne(int i) throws Exception {
        Connection conn = DriverManager.getConnection(URL, "sa", "");
        try (Statement st = conn.createStatement()) {
            st.executeQuery("select name from t where id = " + i).close();
        }
        HELD.add(conn);
    }

    /** Opens a connection and drops all references; eligible for GC so tracking must not pin it. */
    private static void abandonOne(int i) throws Exception {
        Connection conn = DriverManager.getConnection(URL, "sa", "");
        try (Statement st = conn.createStatement()) {
            st.executeQuery("select name from t where id = " + i).close();
        }
        conn = null;
    }
}
