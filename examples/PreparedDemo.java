import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * JDBC PreparedStatement probe demo workload.
 *
 * <p>Production applications almost always use {@code prepareStatement} with parameter
 * placeholders rather than concatenating SQL strings. Because {@code execute()} /
 * {@code executeQuery()} / {@code executeUpdate()} take no SQL argument, the JDBC probe must
 * capture and associate the SQL string with the statement instance at prepare time so it can be
 * retrieved on every execution.
 *
 * <p>This target verifies that each executed prepared statement retains its corresponding SQL
 * template instead of producing empty descriptions.
 */
public class PreparedDemo {

    public static void main(String[] args) throws Exception {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 300;

        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:prep", "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("create table users(id int primary key, name varchar(64), city varchar(64))");
            }
            try (PreparedStatement insert =
                         conn.prepareStatement("insert into users values(?, ?, ?)")) {
                for (int i = 0; i < 500; i++) {
                    insert.setInt(1, i);
                    insert.setString(2, "name" + i);
                    insert.setString(3, "city" + (i % 7));
                    insert.executeUpdate();
                }
            }

            // Execute three distinct prepared statements repeatedly; the UI should display all three SQL templates.
            try (PreparedStatement byId =
                         conn.prepareStatement("select name from users where id = ?");
                 PreparedStatement byCity =
                         conn.prepareStatement("select count(*) from users where city = ?");
                 PreparedStatement bump =
                         conn.prepareStatement("update users set name = ? where id = ?")) {
                long rows = 0;
                for (int i = 0; i < rounds; i++) {
                    byId.setInt(1, i % 500);
                    try (ResultSet rs = byId.executeQuery()) {
                        while (rs.next()) {
                            rows += rs.getString(1).length();
                        }
                    }
                    byCity.setString(1, "city" + (i % 7));
                    try (ResultSet rs = byCity.executeQuery()) {
                        while (rs.next()) {
                            rows += rs.getInt(1);
                        }
                    }
                    bump.setString(1, "n" + i);
                    bump.setInt(2, i % 500);
                    bump.executeUpdate();
                }
                System.out.println("Done: " + rounds + " rounds, rows=" + rows);
            }
        }
    }
}
