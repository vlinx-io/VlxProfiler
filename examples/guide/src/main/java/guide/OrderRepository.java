package guide;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Scenario {@code nplusone}: order report query.
 *
 * <p><b>Planted defect</b>: {@link #report} executes one SQL query to fetch 50 orders and then runs
 * one separate query per order to look up the customer name, issuing 51 SQL queries per report
 * request (the N+1 query anti-pattern). Database round trips scale linearly with row count.
 *
 * <p><b>Expected finding</b>:
 * <ul>
 *   <li>In the JDBC probe, {@code select name from customer where id = ?} executes 50 times per
 *       report request.</li>
 *   <li>When split by HTTP endpoint, both SQL statements appear beneath {@code /orders/report}.</li>
 *   <li>{@code vlx diagnose} flags an N+1 query finding with the repeated SQL and per-request
 *       execution count.</li>
 * </ul>
 *
 * <p><b>Proper fix</b>: fetch orders and customer names in a single {@code JOIN} query; see
 * {@link #reportFixed}.
 */
final class OrderRepository {

    private static final String URL = "jdbc:h2:mem:shop;DB_CLOSE_DELAY=-1";

    private OrderRepository() {
    }

    static void init() throws SQLException {
        try (Connection c = DriverManager.getConnection(URL);
             Statement s = c.createStatement()) {
            s.execute("create table customer (id int primary key, name varchar(64))");
            s.execute("create table orders (id int primary key, customer_id int, amount int)");
            for (int i = 1; i <= 200; i++) {
                s.execute("insert into customer values (" + i + ", 'Customer " + i + "')");
            }
            for (int i = 1; i <= 5000; i++) {
                s.execute("insert into orders values (" + i + ", " + (1 + i % 200) + ", " + (i * 7 % 1000) + ")");
            }
        }
    }

    /** Defective version: 1 query for orders followed by 50 per-row customer lookups. */
    static List<String> report(int offset) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(URL);
             PreparedStatement orders = c.prepareStatement(
                     "select id, customer_id, amount from orders order by id limit 50 offset ?")) {
            orders.setInt(1, offset);
            try (ResultSet rs = orders.executeQuery()) {
                while (rs.next()) {
                    int customerId = rs.getInt("customer_id");
                    try (PreparedStatement customer = c.prepareStatement(
                            "select name from customer where id = ?")) {
                        customer.setInt(1, customerId);
                        try (ResultSet crs = customer.executeQuery()) {
                            String name = crs.next() ? crs.getString(1) : "?";
                            rows.add(rs.getInt("id") + "," + name + "," + rs.getInt("amount"));
                        }
                    }
                }
            }
        }
        return rows;
    }

    /** Fixed version for reference; not called by the running service. */
    static List<String> reportFixed(int offset) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(URL);
             PreparedStatement ps = c.prepareStatement(
                     "select o.id, c.name, o.amount from orders o join customer c on c.id = o.customer_id"
                             + " order by o.id limit 50 offset ?")) {
            ps.setInt(1, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getInt(1) + "," + rs.getString(2) + "," + rs.getInt(3));
                }
            }
        }
        return rows;
    }
}
