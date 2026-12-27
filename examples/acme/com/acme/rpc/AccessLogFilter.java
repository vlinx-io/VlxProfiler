package com.acme.rpc;

import java.util.concurrent.atomic.AtomicLong;

/** Counting filter representing an access-logging layer without adding disk I/O overhead. */
public final class AccessLogFilter implements RpcFilter {

    private final AtomicLong calls = new AtomicLong();

    @Override
    public boolean before(RpcInvocation invocation) {
        calls.incrementAndGet();
        return true;
    }

    @Override
    public void after(RpcInvocation invocation, String result) {
    }

    public long calls() {
        return calls.get();
    }
}
