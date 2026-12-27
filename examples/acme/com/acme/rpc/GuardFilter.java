package com.acme.rpc;

/**
 * Rejects invocations whose argument is null or empty.
 *
 * <p>Kept so the filter chain performs a real check rather than spinning through
 * empty no-ops -- if the target did nothing, measured time would not reflect
 * real framework overhead.
 */
public final class GuardFilter implements RpcFilter {

    private long rejected;

    @Override
    public boolean before(RpcInvocation invocation) {
        if (invocation.getArgument() == null || invocation.getArgument().isEmpty()) {
            rejected++;
            return false;
        }
        return true;
    }

    @Override
    public void after(RpcInvocation invocation, String result) {
    }

    public long rejected() {
        return rejected;
    }
}
