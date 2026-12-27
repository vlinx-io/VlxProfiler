package io.vlinx.profiler.agent.instrument;

import io.vlinx.profiler.protocol.CallTracerData;
import org.junit.jupiter.api.*;
import sample.CallTracerSample;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class CallTracerRuntimeTest {
    @BeforeEach void setup() throws Exception {
        Field f=CallTracerRuntime.class.getDeclaredField("available");f.setAccessible(true);f.set(null,true);
        CallTracerRuntime.control(1,"");CallTracerRuntime.control(3,"maxEvents=100000\nmaxDepth=256\nmaxThreads=256\nclassFilter=\nmethodFilter=");
        InstrumentRuntime.clearAll();InstrumentRuntime.setRecording(true);
    }
    @AfterEach void teardown() throws Exception {CallTracerRuntime.control(1,"");InstrumentRuntime.setRecording(false);CpuRecordingRuntime.install(null);}
    private CallTracerData data() {return CallTracerData.decode(CallTracerRuntime.snapshot());}
    private Class<?> transformed() throws Exception {
        byte[] bytes=getClass().getClassLoader().getResourceAsStream("sample/CallTracerSample.class").readAllBytes();
        AtomicInteger ids=new AtomicInteger(5000);
        var transformer=new InstrumentTransformer(InstrumentFilter.parse("profiled:sample.CallTracerSample"),100,(c,n,d)->ids.getAndIncrement());
        byte[] altered=transformer.transform(getClass().getClassLoader(),"sample/CallTracerSample",null,null,bytes);assertNotNull(altered);
        return new ClassLoader(getClass().getClassLoader()) {Class<?> define(){return defineClass("sample.CallTracerSample",altered,0,altered.length);}}.define();
    }
    @Test void actualBytecodeRecordsRecursionOverloadsAndFinally() throws Exception {
        Class<?> cls=transformed();Object target=cls.getConstructor().newInstance();CallTracerRuntime.control(0,"");
        for(int i=0;i<3;i++)cls.getMethod("repeated",int.class).invoke(target,i);
        cls.getMethod("repeated",long.class).invoke(target,2L);assertEquals(4,cls.getMethod("recursive",int.class).invoke(target,3));
        assertEquals(3,cls.getMethod("catches").invoke(target));
        CallTracerRuntime.control(1,"");CallTracerData d=data();assertEquals(24,d.events.size());
        assertEquals(1,d.events.stream().filter(e->(e.flags&CallTracerData.THREW)!=0).count());
        assertEquals(3,d.events.stream().mapToInt(e->e.depth).max().orElse(-1));assertEquals(0,d.dropped);
        Map<Long,Deque<Long>> stacks=new HashMap<>();long prev=0;
        for(var e:d.events){assertTrue(e.sequence>prev);prev=e.sequence;Deque<Long>s=stacks.computeIfAbsent(e.threadId,k->new ArrayDeque<>());
            if(e.kind==1){assertEquals(s.size(),e.depth);assertEquals(s.isEmpty()?0:s.peek().longValue(),e.parentCallId);s.push(e.callId);}else assertEquals(s.pop().longValue(),e.callId);}
        assertTrue(stacks.values().stream().allMatch(Deque::isEmpty));
    }
    @Test void stopClosesActiveCallsAndClearInvalidatesTokens() {
        CallTracerRuntime.registerMethod(6000,"test.A","work","()V");CallTracerRuntime.control(0,"");Object t=CallTracerRuntime.onEnter(6000);
        CallTracerRuntime.control(1,"");CallTracerRuntime.onExit(t,true);var first=data();assertEquals(2,first.events.size());assertEquals(2,first.events.get(1).flags);
        CallTracerRuntime.control(0,"");CallTracerRuntime.onExit(t,false);assertEquals(0,data().events.size());assertTrue(data().generation>first.generation);
        CallTracerRuntime.control(2,"");assertFalse(data().recording);
    }
    @Test void capacityAndDepthReallyTruncateAndRemainBounded() {
        CallTracerRuntime.control(3,"maxEvents=8\nmaxDepth=2");CallTracerRuntime.registerMethod(6001,"test.B","work","()V");CallTracerRuntime.control(0,"");
        Object outer=CallTracerRuntime.onEnter(6001),inner=CallTracerRuntime.onEnter(6001);assertNull(CallTracerRuntime.onEnter(6001));CallTracerRuntime.onExit(inner,false);CallTracerRuntime.onExit(outer,false);
        for(int i=0;i<10000;i++){Object t=CallTracerRuntime.onEnter(6001);CallTracerRuntime.onExit(t,false);}
        var d=data();assertEquals(8,d.events.size());assertEquals(1,d.depthDropped);assertEquals(d.lastSequence-8,d.dropped);assertTrue(d.firstDroppedSequence>0);
        Field records;try {records=CallTracerRuntime.class.getDeclaredField("records");records.setAccessible(true);assertEquals(64,((long[])records.get(null)).length);}catch(Exception e){throw new RuntimeException(e);}
    }
    @Test void concurrentThreadsRemainIndividuallyPaired() throws Exception {
        CallTracerRuntime.registerMethod(6002,"test.C","work","()V");CallTracerRuntime.control(0,"");List<Thread> threads=new ArrayList<>();
        for(int n=0;n<4;n++){Thread t=new Thread(()->{for(int i=0;i<100;i++){Object tok=CallTracerRuntime.onEnter(6002);CallTracerRuntime.onExit(tok,false);}});threads.add(t);t.start();}
        for(Thread t:threads)t.join(5000);CallTracerRuntime.control(1,"");assertEquals(800,data().events.size());assertEquals(4,data().threads.size());
    }
    @Test void complexityArgumentsAreProvidedOnlyWhenRequested() throws Exception {
        List<Object[]> params=new ArrayList<>();List<Boolean> exits=new ArrayList<>();CpuRecordingRuntime.install(new CpuRecordingRuntime.Listener(){
            public boolean wantsArguments(int id){return true;}public Object onEnter(int id,Object[] a){params.add(a);return id;}public void onExit(Object token,boolean threw){exits.add(threw);}});
        Class<?> cls=transformed();Object t=cls.getConstructor().newInstance();cls.getMethod("repeated",long.class).invoke(t,9L);
        assertEquals(9L,params.get(1)[0]);assertEquals(List.of(false,false),exits);
    }
    @Test void selectedComplexityMethodWorksWithAggregationDisabled() throws Exception {
        List<Object[]> params=new ArrayList<>();List<Boolean> exits=new ArrayList<>();
        CpuRecordingRuntime.install(new CpuRecordingRuntime.Listener(){
            public boolean shouldInstrumentClass(String cls){return cls.equals("sample.CallTracerSample");}
            public boolean shouldInstrument(String c,String n,String d){return n.equals("repeated") && d.equals("(J)J");}
            public boolean wantsArguments(int id){return true;}
            public Object onEnter(int id,Object[] a){params.add(a);return id;}
            public void onExit(Object token,boolean threw){exits.add(threw);}
        });
        byte[] bytes=getClass().getClassLoader().getResourceAsStream("sample/CallTracerSample.class").readAllBytes();
        var transformer=new InstrumentTransformer(InstrumentFilter.parse("profiled:unrelated"),100,(c,n,d)->9000,false);
        byte[] changed=transformer.transform(getClass().getClassLoader(),"sample/CallTracerSample",null,null,bytes);assertNotNull(changed);
        Class<?> cls=new ClassLoader(getClass().getClassLoader()){Class<?> define(){return defineClass("sample.CallTracerSample",changed,0,changed.length);}}.define();
        InstrumentRuntime.setRecording(false);Object target=cls.getConstructor().newInstance();
        cls.getMethod("repeated",int.class).invoke(target,3);cls.getMethod("repeated",long.class).invoke(target,9L);
        assertEquals(1,params.size());assertEquals(9L,params.get(0)[0]);assertEquals(List.of(false),exits);
    }
    @Test void rejectedComplexityEntryDoesNotInvokeExit() {
        AtomicInteger exits=new AtomicInteger();CpuRecordingRuntime.install(new CpuRecordingRuntime.Listener(){
            public boolean wantsArguments(int id){return true;}
            public Object onEnter(int id,Object[] a){return null;}
            public void onExit(Object t,boolean threw){exits.incrementAndGet();}
        });
        Object token=CpuRecordingRuntime.onEnter(1,new Object[0]);assertNull(token);CpuRecordingRuntime.onExit(token,false);assertEquals(0,exits.get());
    }
}
