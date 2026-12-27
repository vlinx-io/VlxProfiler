package com.acme.rpc;

/** Filter invoked before and after each RPC call, chained like in a real RPC framework. */
public interface RpcFilter {

    /** Returns false if this call is rejected, skipping downstream filters and the actual invocation. */
    boolean before(RpcInvocation invocation);

    void after(RpcInvocation invocation, String result);
}
