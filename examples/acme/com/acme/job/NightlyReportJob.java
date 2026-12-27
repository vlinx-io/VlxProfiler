package com.acme.job;

import com.acme.rpc.AcmeInvoker;
import com.acme.rpc.RpcInvocation;

import java.io.IOException;

/**
 * Nightly report job: fetches an order list and then performs per-item point lookups.
 *
 * <p>The server performs extra computation for {@code listOrders}, making this job measurably
 * slower than {@link CleanupJob} so it ranks first when sorted by duration.
 */
public final class NightlyReportJob extends Job {

    /** Number of point lookups per run; exposed as a constant for exact count verification. */
    public static final int LOOKUPS_PER_RUN = 3;

    private final AcmeInvoker invoker;
    private long checksum;

    public NightlyReportJob(AcmeInvoker invoker) {
        super("Nightly Report");
        this.invoker = invoker;
    }

    @Override
    public void run() {
        countRun();
        try {
            String list = invoker.invoke(new RpcInvocation("OrderService", "listOrders",
                    "region=east", invoker.peer()));
            checksum += list == null ? 0 : list.length();
            for (int i = 0; i < LOOKUPS_PER_RUN; i++) {
                String one = invoker.invoke(new RpcInvocation("OrderService", "getOrder",
                        "id=" + i, invoker.peer()));
                checksum += one == null ? 0 : one.length();
            }
        } catch (IOException e) {
            throw new IllegalStateException("Nightly report job failed", e);
        }
    }

    public long checksum() {
        return checksum;
    }
}
