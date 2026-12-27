package com.acme.tenant;

import com.acme.rpc.AcmeInvoker;
import com.acme.rpc.RpcInvocation;

import io.vlinx.profiler.probe.api.VlxProbe;

import java.io.IOException;

/**
 * Per-tenant request gateway with a nested billing step.
 *
 * <p>This class is an annotation-based probe target. Its two methods declare two <b>distinct</b>
 * probe names within the same class to verify that per-class bytecode instrumentation assigns
 * independent probe IDs to each method rather than collapsing them into one entry.
 *
 * <p>{@code handle} acts as a splitting boundary: every RPC issued while it runs is attributed to
 * the corresponding tenant ID. Answering "which tenant is slow?" and "where is that tenant spending
 * time?" relies on domain-specific tenant identity that external infrastructure cannot infer.
 */
public final class TenantGateway {

    private final AcmeInvoker invoker;
    private long handled;
    private long charged;

    public TenantGateway(AcmeInvoker invoker) {
        this.invoker = invoker;
    }

    /** Splitting boundary whose payload description is the tenant ID. */
    @VlxProbe(name = "tenant", displayName = "By Tenant", split = true, payload = "tenantId")
    public void handle(String tenantId, int items) {
        handled++;
        try {
            for (int i = 0; i < items; i++) {
                invoker.invoke(new RpcInvocation("OrderService", "getOrder",
                        tenantId + "/" + i, invoker.peer()));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Work failed for tenant " + tenantId, e);
        }
        charge("standard", items);
    }

    /** Payload-recording probe capturing the billing plan; called inside {@code handle}, so attributed to the tenant. */
    @VlxProbe(name = "billing", displayName = "Billing", payload = "plan")
    public String charge(String plan, int items) {
        charged++;
        long amount = 0;
        for (int i = 0; i < items; i++) {
            amount += "premium".equals(plan) ? 20 : 10;
        }
        return plan + ":" + amount;
    }

    public long handled() {
        return handled;
    }

    public long charged() {
        return charged;
    }
}
