package com.acme.rpc;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * Wire codec for RPC frames: length-prefixed UTF-8 strings.
 *
 * <p>Using real serialization over sockets rather than passing objects directly ensures probes
 * measure an actual network round trip instead of an in-process method call.
 */
final class Codec {

    private Codec() {
    }

    static void writeRequest(DataOutputStream out, RpcInvocation invocation) throws IOException {
        out.writeUTF(invocation.getServiceName());
        out.writeUTF(invocation.getMethodName());
        out.writeUTF(invocation.getArgument());
        out.flush();
    }

    static String[] readRequest(DataInputStream in) throws IOException {
        return new String[]{in.readUTF(), in.readUTF(), in.readUTF()};
    }

    static void writeResponse(DataOutputStream out, String result) throws IOException {
        out.writeUTF(result);
        out.flush();
    }

    static String readResponse(DataInputStream in) throws IOException {
        return in.readUTF();
    }
}
