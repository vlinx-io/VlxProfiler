package guide;

import com.sun.management.HotSpotDiagnosticMXBean;
import org.apache.catalina.Context;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Server for the vlx-profiler getting-started guide: an e-commerce order service with eight known
 * performance defects.
 *
 * <pre>
 *   java -jar guide-shop.jar                 Start the server and wait for the load client
 *   java -jar guide-shop.jar --hprof x.hprof Write a heap dump before exiting
 * </pre>
 *
 * <p>The server exposes all endpoints simultaneously; which defect is triggered depends on the
 * endpoint targeted by {@link LoadClient}. Attach the profiler agent to this server JVM only.
 *
 * <p>Exits cleanly on a {@code /shutdown} request or Ctrl-C, allowing JVM shutdown hooks to run so
 * vlx-profiler and JProfiler write their snapshots on exit.
 */
public final class ShopApp {

    static final int DEFAULT_PORT = 19890;

    private ShopApp() {
    }

    public static void main(String[] args) throws Exception {
        if (Args.has(args, "--help") || Args.has(args, "-h")) {
            printUsage();
            return;
        }
        int port = Integer.parseInt(Args.value(args, "--port", String.valueOf(DEFAULT_PORT)));
        String hprof = Args.value(args, "--hprof", null);

        OrderRepository.init();
        startTomcat(port, hprof);
        System.out.printf("Server started at http://127.0.0.1:%d (PID %d)%n", port, ProcessHandle.current().pid());
        System.out.println("Trigger a scenario with the load client: java -cp guide-shop.jar guide.LoadClient --scenario cpu");

        // Tomcat threads are non-daemon, so the main thread simply blocks here.
        Thread.currentThread().join();
    }

    private static void startTomcat(int port, String hprof) throws Exception {
        Path base = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "guide-tomcat");
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(base.toString());
        Connector connector = new Connector();
        connector.setPort(port);
        // Bind to IPv4 loopback only
        connector.setProperty("address", "127.0.0.1");
        connector.setProperty("maxThreads", "64");
        tomcat.setConnector(connector);
        Context ctx = tomcat.addContext("", new File(base.toString()).getAbsolutePath());
        Tomcat.addServlet(ctx, "shop", new ShopServlet(() -> shutdown(hprof)));
        ctx.addServletMappingDecoded("/*", "shop");
        tomcat.start();
    }

    /**
     * Exits the JVM process.
     *
     * <p>Skips graceful Tomcat shutdown because deadlocked request threads in the deadlock scenario
     * never terminate. {@code System.exit} still runs JVM shutdown hooks so the profiler writes its
     * snapshot cleanly.
     */
    private static void shutdown(String hprof) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(200); // Allow the /shutdown HTTP response to flush first
                if (hprof != null) {
                    dumpHeap(hprof);
                }
            } catch (Exception e) {
                System.out.println("Failed to write heap dump: " + e);
            }
            System.out.println("Server exiting");
            System.exit(0);
        }, "shutdown");
        t.start();
    }

    private static void dumpHeap(String path) throws Exception {
        Path target = Path.of(path).toAbsolutePath();
        Files.deleteIfExists(target);
        HotSpotDiagnosticMXBean bean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        bean.dumpHeap(target.toString(), true);
        System.out.println("Heap dump written to " + target);
    }

    private static void printUsage() {
        System.out.println("""
                vlx-profiler Getting-Started Guide: Shop Order Service

                Start server: java -jar guide-shop.jar [--port PORT] [--hprof PATH]
                Load client:  java -cp guide-shop.jar guide.LoadClient --scenario <SCENARIO> [--seconds N] [--threads N] [--shutdown]

                  --port <PORT>       Server port (default: 19890)
                  --hprof <PATH>      Write a heap dump before server exit
                  --shutdown          Shut down the server when load generation finishes

                Scenarios
                  cpu          Price calculation recompiles a regex on every loop iteration
                  leak         Session cache inserts without eviction, causing unbounded heap growth
                  lock         Inventory reservation holds a single global lock across a wait
                  deadlock     Two opposite transfers acquire account locks in opposite orders
                  nplusone     Order report loads orders and then queries each customer one by one
                  exceptions   Quantity parser uses exceptions for normal control flow
                  gc           Report export allocates large volumes of temporary objects in one shot
                  starvation   Thread-pool tasks submit child tasks to the same pool and block
                  all          All seven non-deadlock defects active at once
                """);
    }
}
