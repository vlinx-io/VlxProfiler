import com.acme.rpc.AcmeInvoker;
import com.acme.rpc.AcmeServer;
import com.acme.tenant.TenantGateway;

/**
 * Target application for annotation-based custom probes: two methods are annotated
 * with distinct probe names, one for splitting and one for recording payloads.
 *
 * <p>Verifies splitting by a custom business dimension when the application source
 * can be modified. Here the dimension is tenant: externally, requests from all
 * three tenants look identical, and only the application code knows how to split
 * them.
 *
 * <p>See {@code examples/acme/README.md} for build and run instructions. Note that
 * compilation requires {@code -parameters} so parameter names referenced by
 * annotations (such as {@code payload = "tenantId"}) are preserved in bytecode.
 */
public final class AnnotationProbeDemo {

    /** Number of items per tenant per round; exposed as constants for exact verification. */
    public static final int[] ITEMS_PER_TENANT = {5, 3, 2};
    public static final int ROUNDS = 10;

    private AnnotationProbeDemo() {
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 18790;

        try (AcmeServer server = new AcmeServer(port);
             AcmeInvoker invoker = new AcmeInvoker("127.0.0.1", server.port())) {

            TenantGateway gateway = new TenantGateway(invoker);
            for (int round = 0; round < ROUNDS; round++) {
                for (int t = 0; t < ITEMS_PER_TENANT.length; t++) {
                    gateway.handle("tenant-" + t, ITEMS_PER_TENANT[t]);
                }
            }

            long expectedCalls = 0;
            for (int items : ITEMS_PER_TENANT) {
                expectedCalls += (long) items * ROUNDS;
            }
            System.out.println("Done: handled=" + gateway.handled() + ", charged="
                    + gateway.charged() + ", rpcCalls=" + invoker.calls() + " (expected "
                    + expectedCalls + "), port=" + server.port());
            if (invoker.calls() != expectedCalls) {
                System.out.println("Internal call count mismatch in target app; aborting verification");
                System.exit(1);
            }
        }
    }
}
