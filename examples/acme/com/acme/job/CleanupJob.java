package com.acme.job;

import com.acme.rpc.AcmeInvoker;
import com.acme.rpc.RpcInvocation;

import java.io.IOException;

/** Cleanup job: issues one purge RPC per run. Lighter than the report job to verify per-job splitting. */
public final class CleanupJob extends Job {

    private final AcmeInvoker invoker;
    private long checksum;

    public CleanupJob(AcmeInvoker invoker) {
        super("Expired Cleanup");
        this.invoker = invoker;
    }

    @Override
    public void run() {
        countRun();
        try {
            String reply = invoker.invoke(new RpcInvocation("OrderService", "purgeExpired",
                    "days=30", invoker.peer()));
            checksum += reply == null ? 0 : reply.length();
        } catch (IOException e) {
            throw new IllegalStateException("Cleanup job failed", e);
        }
    }

    public long checksum() {
        return checksum;
    }
}
