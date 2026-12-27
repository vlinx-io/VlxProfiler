import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Persistence;
import jakarta.persistence.Table;

import java.util.List;
import java.util.Map;

/**
 * Hibernate target workload containing an intentional N+1 query pattern.
 *
 * <p>Demonstrates the correlation value added by the JPA probe over raw JDBC profiling.
 *
 * <p>{@link #nPlusOne} loads a batch of orders and then reads each order's customer. Because
 * {@code customer} is lazily fetched, every access triggers an extra SQL {@code SELECT}. In
 * the JDBC view alone, those queries appear only as a frequently executed {@code SELECT} with
 * no obvious origin in application SQL. With JPA probe correlation, those statements are
 * attributed to the originating JPA query.
 *
 * <p>{@link #fetchJoin} performs the same lookup cleanly in a single SQL statement as a control.
 */
public class JpaDemo {

    // Nested entity classes default to names like JpaDemo$Customer in Hibernate,
    // which cannot be referenced in JPQL; assign explicit short entity names.
    @Entity(name = "Customer")
    @Table(name = "customer")
    public static class Customer {
        @Id
        @GeneratedValue
        Long id;
        String name;
        String city;

        /**
         * Lazy associations return a proxy; invoking a method triggers initialization,
         * whereas direct field access reads null. This implicit SQL-on-access behavior
         * is exactly why N+1 queries are hard to spot without JPA correlation.
         */
        public String name() {
            return name;
        }
    }

    @Entity(name = "Order")
    @Table(name = "shop_order")
    public static class Order {
        @Id
        @GeneratedValue
        Long id;
        int amount;
        @ManyToOne(fetch = FetchType.LAZY)
        Customer customer;
    }

    public static void main(String[] args) {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 20;

        EntityManagerFactory factory = Persistence.createEntityManagerFactory(
                "vlx-demo", Map.of(
                        "jakarta.persistence.jdbc.url", "jdbc:h2:mem:jpa;DB_CLOSE_DELAY=-1",
                        "jakarta.persistence.jdbc.user", "sa",
                        "jakarta.persistence.jdbc.password", "",
                        "hibernate.hbm2ddl.auto", "create-drop",
                        "hibernate.show_sql", "false"));

        seed(factory);
        for (int i = 0; i < rounds; i++) {
            nPlusOne(factory);
            fetchJoin(factory);
            findOne(factory, 1L);
        }
        System.out.println("Done: " + rounds + " rounds");
        factory.close();
    }

    private static void seed(EntityManagerFactory factory) {
        EntityManager em = factory.createEntityManager();
        em.getTransaction().begin();
        for (int i = 0; i < 30; i++) {
            Customer c = new Customer();
            c.name = "name" + i;
            c.city = "city" + (i % 5);
            em.persist(c);
            Order o = new Order();
            o.amount = i * 7;
            o.customer = c;
            em.persist(o);
        }
        em.getTransaction().commit();
        em.close();
    }

    /** One query followed by 30 lazy-load SELECTs whose origin is hidden in raw JDBC views. */
    private static void nPlusOne(EntityManagerFactory factory) {
        EntityManager em = factory.createEntityManager();
        List<Order> orders = em.createQuery("select o from Order o", Order.class).getResultList();
        long total = 0;
        for (Order o : orders) {
            total += o.customer.name().length();   // Triggers a lazy SELECT per order.
        }
        if (total < 0) {
            System.out.println("Dead-code elimination guard");
        }
        em.close();
    }

    /** Proper query using JOIN FETCH to load orders and customers in one SQL query. */
    private static void fetchJoin(EntityManagerFactory factory) {
        EntityManager em = factory.createEntityManager();
        List<Order> orders = em
                .createQuery("select o from Order o join fetch o.customer", Order.class)
                .getResultList();
        long total = 0;
        for (Order o : orders) {
            total += o.customer.name().length();
        }
        if (total < 0) {
            System.out.println("Dead-code elimination guard");
        }
        em.close();
    }

    /** Primary-key lookup via {@code EntityManager.find}, whose description should be the entity name. */
    private static void findOne(EntityManagerFactory factory, long id) {
        EntityManager em = factory.createEntityManager();
        Order o = em.find(Order.class, id);
        if (o != null && o.amount < 0) {
            System.out.println("Dead-code elimination guard");
        }
        em.close();
    }
}
