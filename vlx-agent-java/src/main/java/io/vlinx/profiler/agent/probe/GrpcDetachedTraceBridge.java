package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.trace.TraceContext;

/** Adapter bridging {@link GrpcRuntime.TraceBridge} to {@link TraceContext} detached spans; thread-local scope tokens are always restored in {@code finally} on the adopting thread. */
final class GrpcDetachedTraceBridge implements GrpcRuntime.TraceBridge {
    public Object beginClient(int nameIdx) { return TraceContext.beginDetachedClient(nameIdx); }
    public Object beginServer(String header,int nameIdx) { return TraceContext.beginDetachedServer(header,nameIdx); }
    public String header(Object span) { return TraceContext.detachedTraceparent((TraceContext.DetachedSpan)span); }
    public Object enter(Object span) { return TraceContext.adoptDetached((TraceContext.DetachedSpan)span); }
    public void leave(Object token) { TraceContext.leaveDetached(token); }
    public void finish(Object span) { TraceContext.finishDetached((TraceContext.DetachedSpan)span); }
}
