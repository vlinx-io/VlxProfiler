package io.vlinx.profiler.agent.probe;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import static org.junit.jupiter.api.Assertions.*;

class GrpcLifecycleTest {
    public enum Shape { UNARY, SERVER_STREAMING, CLIENT_STREAMING, BIDI_STREAMING }
    public static final class Descriptor {
        private final String name;
        private final Shape type;
        Descriptor(String name,Shape type) { this.name=name; this.type=type; }
        public String getFullMethodName() { return name; }
        public Shape getType() { return type; }
    }
    public enum Code { OK(0), CANCELLED(1), INVALID_ARGUMENT(3); final int n; Code(int n) { this.n=n; } public int value() { return n; } }
    public static final class Status { final Code code; Status(Code code) { this.code=code; } public Code getCode() { return code; } }
    @BeforeEach void setup() {
        ProbeRuntime.reset(); GrpcRuntime.reset(); ProbeRuntime.setRecording(true);
        ProbeRuntime.setSink((id,flags,payload,split,duration)->{});
        ProbePayloadCache.setInterner(new ProbePayloadCache.Interner() {
            public int intern(String s) { return s==null?0:s.hashCode()&0x7fffffff; }
            public void noteSample(int id,String s) { }
        });
    }
    @AfterEach void finish() { ProbeRuntime.setRecording(false); GrpcRuntime.setTraceBridge(null); GrpcRuntime.reset(); ProbeRuntime.setSink(null); ProbePayloadCache.setInterner(null); }
    @Test void recordsFullNameBothDirectionsAndTerminalStatusOnce() {
        for(Code status:Code.values()) {
            Object call=new Object(),listener=new Object();
            GrpcCallMetadata.bind(call,new Descriptor("orders.Service/Upload",Shape.CLIENT_STREAMING));
            Object ticket=GrpcRuntime.start(7,call,listener,null); GrpcRuntime.started(ticket,null);
            for(int i=0;i<5;i++) GrpcRuntime.sent(call);
            GrpcRuntime.received(listener); GrpcRuntime.close(listener,new Status(status));
            GrpcRuntime.close(listener,new Status(Code.OK));
        }
        List<GrpcRuntime.Result> out=GrpcRuntime.query(0,10);
        assertEquals(3,out.size());
        for(GrpcRuntime.Result r:out) { assertEquals("orders.Service/Upload",r.methodFullName); assertEquals(5,r.sentMessages); assertEquals(1,r.receivedMessages); assertTrue(r.durationNanos>=0); }
        assertEquals("OK",out.get(0).terminalState); assertEquals("CANCELLED",out.get(1).terminalState); assertEquals("ERROR",out.get(2).terminalState);
        assertEquals(3,ProbeRuntime.streamItems(7)); assertEquals(1,ProbeRuntime.streamClosed(7)); assertEquals(2,ProbeRuntime.streamFailed(7));
    }
    @Test void disabledStartupRegistrationDoesNotAdvertiseOrCollectGrpcRecording() {
        ProbeRuntime.setPayloadResolvers(new Probe[0]);
        GrpcRuntime.setRecording(true);
        assertFalse(GrpcRuntime.isConfigured());assertFalse(GrpcRuntime.isRecording());
        Object call=new Object(),listener=new Object();
        GrpcCallMetadata.bind(call,new Descriptor("orders.Service/Disabled",Shape.UNARY));
        assertNull(GrpcRuntime.start(7,call,listener,null));assertTrue(GrpcRuntime.query(0,10).isEmpty());
        ProbeRuntime.setPayloadResolvers(new Probe[]{new GrpcClientProbe()});
        assertTrue(GrpcRuntime.isConfigured());assertTrue(GrpcRuntime.isRecording());
    }
    @Test void callbackFailureTerminatesExactlyOnceWhenTracingIsDisabled() {
        boolean previous=io.vlinx.profiler.agent.trace.TraceContext.isEnabled();
        io.vlinx.profiler.agent.trace.TraceContext.setEnabled(false);
        try {
            Object call=new Object(),listener=new Object();
            GrpcCallMetadata.bind(call,new Descriptor("orders.Service/CallbackFailure",Shape.UNARY));
            GrpcRuntime.started(GrpcRuntime.start(7,call,listener,null),null);
            Object callback=GrpcRuntime.enterCallback(listener);assertNotNull(callback);
            GrpcRuntime.leaveCallback(callback,new IllegalStateException("callback failure"));
            GrpcRuntime.close(listener,new Status(Code.OK));
            var result=GrpcRuntime.query(0,10);assertEquals(1,result.size());
            assertEquals("EXCEPTION",result.get(0).terminalState);assertEquals(-1,result.get(0).statusCode);assertEquals(0,result.get(0).spanId);
        } finally {io.vlinx.profiler.agent.trace.TraceContext.setEnabled(previous);}
    }
    @Test void zeroMessageFailureAndStartExceptionAreComplete() {
        Object call=new Object(),listener=new Object();
        GrpcCallMetadata.bind(call,new Descriptor("orders.Service/Fail",Shape.BIDI_STREAMING));
        Object ticket=GrpcRuntime.start(7,call,listener,null);
        GrpcRuntime.started(ticket,new IllegalStateException());
        GrpcRuntime.close(listener,new Status(Code.INVALID_ARGUMENT));
        GrpcRuntime.Result r=GrpcRuntime.query(0,10).get(0);
        assertEquals("EXCEPTION",r.terminalState); assertEquals(-1,r.statusCode); assertEquals(0,r.sentMessages); assertEquals(0,r.receivedMessages);
        assertEquals(1,GrpcRuntime.query(0,10).size());
    }
    @Test void concurrentCallsDoNotShareNamesOrCounts() throws Exception {
        int calls=120; ExecutorService workers=Executors.newFixedThreadPool(8);
        CountDownLatch done=new CountDownLatch(calls);
        try {
            for(int i=0;i<calls;i++) { final int n=i;
                workers.submit(()->{ try {
                    Object call=new Object(),listener=new Object();
                    GrpcCallMetadata.bind(call,new Descriptor("orders.Service/M"+n,Shape.BIDI_STREAMING));
                    Object ticket=GrpcRuntime.start(7,call,listener,null); GrpcRuntime.started(ticket,null);
                    for(int j=0;j<n%7;j++) GrpcRuntime.sent(call);
                    for(int j=0;j<n%5;j++) GrpcRuntime.received(listener);
                    GrpcRuntime.close(listener,new Status(Code.OK));
                } finally { done.countDown(); } });
            }
            assertTrue(done.await(15,TimeUnit.SECONDS));
            List<GrpcRuntime.Result> results=GrpcRuntime.query(0,1000); assertEquals(calls,results.size());
            for(GrpcRuntime.Result r:results) { int n=Integer.parseInt(r.methodFullName.substring(r.methodFullName.lastIndexOf('M')+1)); assertEquals(n%7,r.sentMessages); assertEquals(n%5,r.receivedMessages); }
        } finally { workers.shutdownNow(); }
    }
    @Test void sendAfterTerminalDoesNotChangeCompletedCounts() {
        Object call=new Object(),listener=new Object();
        Object ticket=GrpcRuntime.start(7,call,listener,null); GrpcRuntime.started(ticket,null);
        GrpcRuntime.close(listener,new Status(Code.OK)); GrpcRuntime.sent(call); GrpcRuntime.received(listener);
        assertEquals(0,GrpcRuntime.query(0,1).get(0).sentMessages);
    }
    @Test void closeRacingWithSendWaitsForSuccessfulHandoffCount() {
        Object call=new Object(),listener=new Object();
        Object ticket=GrpcRuntime.start(7,call,listener,null); GrpcRuntime.started(ticket,null);
        Object sending=GrpcRuntime.sending(call);
        GrpcRuntime.close(listener,new Status(Code.OK));
        assertTrue(GrpcRuntime.query(0,10).isEmpty());
        GrpcRuntime.sent(sending,null);
        assertEquals(1,GrpcRuntime.query(0,10).get(0).sentMessages);
        assertEquals(1,GrpcRuntime.query(0,10).size());
    }

    @Test void callbackRestoresContextAndUncaughtExceptionFinishesOnce() {
        ThreadLocal<Object> current=new ThreadLocal<>();Object outer=new Object();current.set(outer);
        GrpcRuntime.setTraceBridge(new GrpcRuntime.TraceBridge() {
            public Object beginClient(int name) {return new Object();}
            public Object beginServer(String header,int name) {return new Object();}
            public String header(Object span) {return null;}
            public Object enter(Object span) {Object previous=current.get();current.set(span);return previous;}
            public void leave(Object scope) {current.set(scope);}
            public void finish(Object span) { }
        });
        Object call=new Object(),listener=new Object();Object start=GrpcRuntime.start(7,call,listener,null);GrpcRuntime.started(start,null);
        assertSame(outer,current.get());Object callback=GrpcRuntime.enterCallback(listener);assertNotSame(outer,current.get());
        GrpcRuntime.leaveCallback(callback,new IllegalStateException("callback"));assertSame(outer,current.get());
        GrpcRuntime.close(listener,new Status(Code.OK));assertEquals(1,GrpcRuntime.query(0,10).size());assertEquals("EXCEPTION",GrpcRuntime.query(0,10).get(0).terminalState);
    }
    @Test void stopDoesNotLoseCountsForAlreadyAcceptedCall() {
        Object call=new Object(),listener=new Object();Object start=GrpcRuntime.start(7,call,listener,null);GrpcRuntime.started(start,null);
        GrpcRuntime.setRecording(false);Object send=GrpcRuntime.sending(call);GrpcRuntime.sent(send,null);GrpcRuntime.received(listener);
        GrpcRuntime.close(listener,new Status(Code.OK));var result=GrpcRuntime.query(0,10).get(0);assertEquals(1,result.sentMessages);assertEquals(1,result.receivedMessages);
        assertNull(GrpcRuntime.start(7,new Object(),new Object(),null));GrpcRuntime.clear();assertTrue(GrpcRuntime.query(0,10).isEmpty());
    }
    @Test void delayedListenerAndRealCallKeepOneNamedSpanAndTerminalResult() {
        Object pending=new Object(),listener=new Object(),wrapper=new Object(),realCall=new Object();
        GrpcCallMetadata.bind(pending,new Descriptor("orders.Service/Delayed",Shape.UNARY));
        Object first=GrpcRuntime.start(7,pending,listener,null);GrpcRuntime.bindListenerAlias(wrapper,listener);GrpcRuntime.started(first,null);
        Object second=GrpcRuntime.start(7,realCall,wrapper,null);GrpcRuntime.started(second,null);
        Object sending=GrpcRuntime.sending(realCall);GrpcRuntime.sent(sending,null);GrpcRuntime.received(listener);GrpcRuntime.close(listener,new Status(Code.OK));
        GrpcRuntime.close(wrapper,new Status(Code.OK));var results=GrpcRuntime.query(0,10);assertEquals(1,results.size());
        assertEquals("orders.Service/Delayed",results.get(0).methodFullName);assertEquals(1,results.get(0).sentMessages);assertEquals(1,results.get(0).receivedMessages);assertEquals(0,GrpcRuntime.pending());
    }

}
