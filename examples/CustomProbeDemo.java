import com.acme.job.CleanupJob;
import com.acme.job.NightlyReportJob;
import com.acme.rpc.AcmeInvoker;
import com.acme.rpc.AcmeServer;
import com.acme.rpc.RpcInvocation;

/**
 * Custom probe demo: a standalone RPC framework unknown to any built-in probe, plus two batch jobs.
 *
 * <p>Verifies that users can instrument their own frameworks purely via configuration without
 * modifying agent code. No built-in probe targets (JDBC, Servlet, Redis) are used here—only a
 * custom TCP-based RPC framework.
 *
 * <p>The companion probe definition lives in {@code examples/acme/probes.yaml}; see
 * {@code examples/acme/README.md} for usage.
 *
 * <p>Iteration counts are exposed as constants so verifiers can check exact totals:
 * <ul>
 *   <li>Report job runs {@value #REPORT_RUNS} times, each issuing 1 list call plus
 *       {@link NightlyReportJob#LOOKUPS_PER_RUN} point lookups</li>
 *   <li>Cleanup job runs {@value #CLEANUP_RUNS} times, each issuing 1 delete call</li>
 *   <li>Additionally, {@value #DIRECT_CALLS} direct RPC calls are issued outside any job to verify
 *       that unsplit calls are not misattributed to a job</li>
 * </ul>
 */
public final class CustomProbeDemo {

    public static final int REPORT_RUNS = 20;
    public static final int CLEANUP_RUNS = 30;
    public static final int DIRECT_CALLS = 15;

    private CustomProbeDemo() {
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 18787;

        try (AcmeServer server = new AcmeServer(port);
             AcmeInvoker invoker = new AcmeInvoker("127.0.0.1", server.port())) {

            NightlyReportJob report = new NightlyReportJob(invoker);
            CleanupJob cleanup = new CleanupJob(invoker);

            for (int i = 0; i < REPORT_RUNS; i++) {
                report.run();
            }
            for (int i = 0; i < CLEANUP_RUNS; i++) {
                cleanup.run();
            }
            for (int i = 0; i < DIRECT_CALLS; i++) {
                invoker.invoke(new RpcInvocation("UserService", "getUser", "id=" + i,
                        invoker.peer()));
            }

            long expectedCalls = (long) REPORT_RUNS * (1 + NightlyReportJob.LOOKUPS_PER_RUN)
                    + CLEANUP_RUNS + DIRECT_CALLS;
            System.out.println("Completed: RPC calls=" + invoker.calls() + " (expected "
                    + expectedCalls + "), reportRuns=" + report.runs() + ", cleanupRuns="
                    + cleanup.runs() + ", port=" + server.port());
            if (invoker.calls() != expectedCalls) {
                System.out.println("Self-check mismatch in demo workload; aborting.");
                System.exit(1);
            }
        }
    }
}
