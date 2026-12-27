import java.rmi.Remote;
import java.rmi.RemoteException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.UnicastRemoteObject;
import java.util.Hashtable;

import javax.naming.Context;
import javax.naming.InitialContext;

/**
 * Target workload for the JNDI and RMI probes.
 *
 * <p>Like {@code files}, {@code sockets}, and {@code processes}, both probes instrument
 * core JDK packages ({@code javax.naming} and {@code sun.rmi}), so the probe runtime must
 * be appended to the bootstrap classpath. Enable them with {@code probes=jndi:rmi}.
 *
 * <p><b>Zero external dependencies.</b> The built-in RMI registry acts as a JNDI service
 * provider ({@code com.sun.jndi.rmi.registry.RegistryContextFactory}), allowing a single
 * process to start the registry, perform JNDI lookups against it, and invoke remote methods
 * on the returned stub without an external container or extra JARs.
 *
 * <p>Operation counts are exposed as constants for automated verification.
 *
 * <p>Usage: {@code java JndiRmiDemo [port]}. Listens exclusively on {@code 127.0.0.1}.
 */
public class JndiRmiDemo {

    /** Number of JNDI lookups to perform. */
    static final int LOOKUPS = 12;
    /** Number of RMI remote invocations on the looked-up stub. */
    static final int CALLS = 20;
    /** Registry port (non-default port instead of standard RMI 1099). */
    static final int PORT = 18799;

    /** Remote interface whose method name appears in the RMI probe description. */
    public interface OrderService extends Remote {
        int placeOrder(int amount) throws RemoteException;
    }

    /** Minimal implementation so measurements reflect RMI round-trip latency, not business logic. */
    public static class OrderServiceImpl implements OrderService {
        @Override
        public int placeOrder(int amount) {
            return amount + 1;
        }
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;
        // Pin exported stubs to loopback so connections stay local regardless of host networking.
        System.setProperty("java.rmi.server.hostname", "127.0.0.1");

        Registry registry = LocateRegistry.createRegistry(port);
        OrderServiceImpl impl = new OrderServiceImpl();
        OrderService stub = (OrderService) UnicastRemoteObject.exportObject(impl, 0);
        registry.rebind("orderService", stub);
        System.out.println("RMI registry listening on 127.0.0.1:" + port);

        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY,
                "com.sun.jndi.rmi.registry.RegistryContextFactory");
        env.put(Context.PROVIDER_URL, "rmi://127.0.0.1:" + port);

        // Perform JNDI lookups with a fresh InitialContext each time so every lookup hits the registry.
        OrderService looked = null;
        for (int i = 0; i < LOOKUPS; i++) {
            InitialContext context = new InitialContext(env);
            try {
                looked = (OrderService) context.lookup("orderService");
            } finally {
                context.close();
            }
        }
        System.out.println("Completed " + LOOKUPS + " JNDI lookups");

        // Invoke remote calls on the stub; each call performs a real network round-trip.
        int total = 0;
        for (int i = 0; i < CALLS; i++) {
            total += looked.placeOrder(i);
        }
        System.out.println("Completed " + CALLS + " RMI calls, sum=" + total);

        UnicastRemoteObject.unexportObject(impl, true);
        UnicastRemoteObject.unexportObject(registry, true);
        System.out.println("Done");
    }
}
