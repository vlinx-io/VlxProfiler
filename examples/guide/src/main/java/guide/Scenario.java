package guide;

import java.util.List;

/**
 * Eight scenarios, each isolating a single deliberately planted performance defect in the service.
 *
 * <p>Each scenario triggers one defect so analysis has a single clear ground truth: if multiple
 * issues fired at once, the #1 finding could belong to another issue and confuse first-time users.
 * Use {@link #ALL} to observe all non-deadlock defects running simultaneously.
 */
enum Scenario {

    CPU("cpu", "Price calculation recompiles a regex on every loop iteration",
            List.of("/price")),
    LEAK("leak", "Session cache inserts without eviction, causing unbounded heap growth",
            List.of("/login")),
    LOCK("lock", "Inventory reservation holds a single global lock across a wait",
            List.of("/reserve")),
    DEADLOCK("deadlock", "Two opposite transfers acquire account locks in opposite orders",
            List.of("/ping"),
            List.of("/transfer?from=A&to=B", "/transfer?from=B&to=A")),
    NPLUSONE("nplusone", "Order report loads orders and then queries each customer one by one",
            List.of("/orders/report")),
    EXCEPTIONS("exceptions", "Quantity parser uses exceptions for normal control flow",
            List.of("/cart")),
    GC("gc", "Report export allocates large volumes of temporary objects in one shot",
            List.of("/export")),
    STARVATION("starvation", "Thread-pool tasks submit child tasks to the same pool and block",
            List.of("/orders/submit")),
    ALL("all", "All seven non-deadlock defects active at once",
            List.of("/price", "/login", "/reserve", "/orders/report", "/cart", "/export",
                    "/orders/submit"));

    final String id;
    final String problem;
    /** Endpoints repeatedly requested by load-generator threads. */
    final List<String> paths;
    /**
     * One-shot requests fired concurrently at startup.
     *
     * <p>Used only by the deadlock scenario: a single opposite-direction transfer pair permanently
     * deadlocks two request threads, while subsequent load requests only {@code /ping}. Repeatedly
     * sending transfers would eventually block every Tomcat worker thread and stall the entire
     * server instead of leaving a clean two-thread deadlock.
     */
    final List<String> prelude;

    Scenario(String id, String problem, List<String> paths) {
        this(id, problem, paths, List.of());
    }

    Scenario(String id, String problem, List<String> paths, List<String> prelude) {
        this.id = id;
        this.problem = problem;
        this.paths = paths;
        this.prelude = prelude;
    }

    static Scenario parse(String id) {
        for (Scenario s : values()) {
            if (s.id.equals(id)) {
                return s;
            }
        }
        throw new IllegalArgumentException("Unknown scenario: " + id + ". Available scenarios: " + ids());
    }

    static String ids() {
        StringBuilder sb = new StringBuilder();
        for (Scenario s : values()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(s.id);
        }
        return sb.toString();
    }
}
