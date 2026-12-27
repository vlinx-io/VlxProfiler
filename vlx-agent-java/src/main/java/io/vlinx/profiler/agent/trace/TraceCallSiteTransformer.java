package io.vlinx.profiler.agent.trace;

import io.vlinx.profiler.agent.transform.CallSiteTransformer;

import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Rewrites outbound HTTP send call sites in application classes to replace an immutable request
 * object with a copy carrying a {@code traceparent} header.
 *
 * <pre>
 *   Before: client.send(request, handler)
 *   After:  client.send((HttpRequest) TraceInject.withHeader(request), handler)
 * </pre>
 *
 * <p>See {@link TraceInject} for the rationale and trade-offs, and {@link TraceInjectSites} for
 * the recognized call sites.
 *
 * <p>Unlike cross-thread propagation (where wrapped {@code Runnable} arguments retain the same
 * static type), {@link TraceInject#withHeader(Object)} returns {@code Object} so it can handle
 * both OkHttp and JDK {@code HttpRequest} without a compile-time dependency on either library;
 * therefore a {@code CHECKCAST} back to the declared parameter type is emitted to satisfy the
 * bytecode verifier.
 */
public final class TraceCallSiteTransformer extends CallSiteTransformer {

    @Override
    protected boolean mayContainSite(byte[] classfile) {
        return TraceInjectSites.mayContainSite(classfile);
    }

    @Override
    protected Object matchSite(String inClass, String owner, String name, String descriptor) {
        return TraceInjectSites.match(owner, name, descriptor);
    }

    @Override
    protected int argIndexOf(Object site) {
        return ((TraceInjectSites.Site) site).argIndex;
    }

    @Override
    protected void rewriteArgument(MethodVisitor mv, Object site, Type argType) {
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, TraceInject.INTERNAL_NAME, "withHeader",
                TraceInject.WITH_HEADER_DESC, false);
        // withHeader returns Object, whereas the call site expects the concrete request type;
        // cast back explicitly to avoid VerifyError.
        mv.visitTypeInsn(Opcodes.CHECKCAST, argType.getInternalName());
    }

    @Override
    protected String label() {
        return "Request tracing: call-site rewrite";
    }
}
