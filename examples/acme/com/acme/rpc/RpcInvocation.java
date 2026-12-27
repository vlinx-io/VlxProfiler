package com.acme.rpc;

/**
 * Carries metadata for a single RPC invocation: target service, method name,
 * argument, and destination peer.
 *
 * <p>This class is the extraction target for custom probes. When a probe definition
 * specifies {@code arg0.getMethodName()}, it reads the method name from this object
 * as the payload string.
 */
public final class RpcInvocation {

    private final String serviceName;
    private final String methodName;
    private final String argument;
    private final Peer peer;

    public RpcInvocation(String serviceName, String methodName, String argument, Peer peer) {
        this.serviceName = serviceName;
        this.methodName = methodName;
        this.argument = argument;
        this.peer = peer;
    }

    public String getServiceName() {
        return serviceName;
    }

    /** Single-hop property extraction target. */
    public String getMethodName() {
        return methodName;
    }

    public String getArgument() {
        return argument;
    }

    /** Two-hop property extraction target: {@code arg0.getPeer().getAddress()}. */
    public Peer getPeer() {
        return peer;
    }

    /** Represents a remote call destination. */
    public static final class Peer {
        private final String address;

        public Peer(String address) {
            this.address = address;
        }

        public String getAddress() {
            return address;
        }
    }
}
