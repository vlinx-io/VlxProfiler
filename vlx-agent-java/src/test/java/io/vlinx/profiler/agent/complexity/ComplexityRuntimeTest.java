package io.vlinx.profiler.agent.complexity;
import io.vlinx.profiler.agent.instrument.CpuRecordingRuntime;
import io.vlinx.profiler.protocol.complexity.ComplexityPayload;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
class ComplexityRuntimeTest {
    @BeforeEach void reset(){ComplexityRuntime.resetForTest();}
    private static String configure(int id,long version,String name,String descriptor,String rule) {
        return ComplexityRuntime.control(3,ComplexityPayload.encodeCommand(new ComplexityPayload.Command(1,id,version,0,"example.Work",name,descriptor,rule)));
    }
    private static ComplexityPayload.Data data(){return ComplexityPayload.decode(ComplexityRuntime.snapshot());}
    private static void setup(String descriptor,String rule) {
        assertTrue(configure(0,0,"work",descriptor,rule).startsWith("OK:1:1:"));
        CpuRecordingRuntime.registerMethod(7,"example.Work","work",descriptor);
        assertEquals("OK:0:0:recording",ComplexityRuntime.control(0,""));
    }
    @Test void independentSelectionAndNumericSamplesWithExceptionalCalls() {
        setup("(I)V","p0");assertTrue(CpuRecordingRuntime.shouldInstrument("example.Work","work","(I)V"));
        assertFalse(CpuRecordingRuntime.shouldInstrument("example.Work","work","(J)V"));
        Object outer=CpuRecordingRuntime.onEnter(7,new Object[]{3}),inner=CpuRecordingRuntime.onEnter(7,new Object[]{1});
        CpuRecordingRuntime.onExit(inner,true);CpuRecordingRuntime.onExit(outer,false);
        var d=data();assertEquals(2,d.accepted);assertEquals(1,d.exceptionalCalls);assertEquals(1,d.samples.get(0).n);assertEquals(3,d.samples.get(1).n);assertEquals(0,d.inFlight);
    }
    @Test void extractionFailuresNeverCreateZeroSamples() {
        setup("(Ljava/lang/Object;)V","p0");
        for(Object value:new Object[]{null,-1,1.5,Double.NaN,"secret"}) {
            Object wrapper=CpuRecordingRuntime.onEnter(7,new Object[]{value});
            CpuRecordingRuntime.onExit(wrapper,false);
        }
        var d=data();assertEquals(5,d.extractionFailures);assertEquals(0,d.accepted);assertEquals(5,d.attempted);assertEquals(0,d.inFlight);
    }
    @Test void configurationSwitchKeepsInFlightVersionAndDescriptor() {
        setup("(I)V","p0");Object old=CpuRecordingRuntime.onEnter(7,new Object[]{2});
        assertTrue(configure(1,1,"work","(I)V","p0*2").startsWith("OK:1:2:"));
        Object next=CpuRecordingRuntime.onEnter(7,new Object[]{2});CpuRecordingRuntime.onExit(next,false);CpuRecordingRuntime.onExit(old,false);
        var d=data();assertEquals(2,d.samples.get(0).configVersion);assertEquals(4,d.samples.get(0).n);assertEquals(1,d.samples.get(1).configVersion);assertEquals(2,d.samples.get(1).n);
        assertTrue(configure(1,1,"work","(I)V","p0").startsWith("ERROR:CONFLICT:"));
        assertEquals(2,d.configs.size());
    }
    @Test void stopAndClearDiscardOutstandingTokensAndPreventDoubleExit() {
        setup("(I)V","p0");Object token=CpuRecordingRuntime.onEnter(7,new Object[]{5});
        ComplexityRuntime.control(1,"");CpuRecordingRuntime.onExit(token,false);assertEquals(0,data().accepted);assertEquals(1,data().discardedInFlight);
        assertFalse(CpuRecordingRuntime.wantsArguments(7));ComplexityRuntime.control(0,"");
        token=CpuRecordingRuntime.onEnter(7,new Object[]{6});CpuRecordingRuntime.onExit(token,false);CpuRecordingRuntime.onExit(token,false);assertEquals(1,data().accepted);
        ComplexityRuntime.control(2,"");assertEquals(0,data().accepted);assertTrue(data().recording);
        ComplexityRuntime.control(1,"");long previous=data().generation;
        ComplexityRuntime.control(2,"");assertTrue(data().generation>previous);assertFalse(data().recording);
    }
    @Test void boundedCapacityAndMetadataDeletionRemainAuditable() {
        assertEquals("OK:0:0:capacity",ComplexityRuntime.control(3,ComplexityPayload.encodeCommand(new ComplexityPayload.Command(3,0,0,2,null,null,null,null))));
        setup("(J)V","p0");for(int i=0;i<10;i++){Object t=CpuRecordingRuntime.onEnter(7,new Object[]{(long)i});CpuRecordingRuntime.onExit(t,i==9);}
        var d=data();assertEquals(2,d.accepted);assertEquals(8,d.dropped);assertEquals(10,d.sequence);assertEquals(1,d.exceptionalCalls);assertEquals(2,d.samples.size());
        assertTrue(ComplexityRuntime.control(3,ComplexityPayload.encodeCommand(new ComplexityPayload.Command(2,1,1,0,null,null,null,null))).endsWith(":deleted"));
        assertFalse(CpuRecordingRuntime.wantsArguments(7));assertEquals(2,data().samples.size());
    }
    @Test void invalidRulesAndIdentityFailBeforePublishingConfiguration() {
        for(String rule:new String[]{"p1","p0.toString()","length(p0)"})assertTrue(configure(0,0,"work","(I)V",rule).startsWith("ERROR:INVALID:"));
        assertTrue(configure(0,0,"<init>","(I)V","p0").startsWith("ERROR:INVALID:"));assertEquals(0,data().configs.size());
        assertTrue(configure(0,0,"work-mangled","(I)V","p0").startsWith("OK:1:1:"));
        assertTrue(CpuRecordingRuntime.shouldInstrument("example.Work","work-mangled","(I)V"));
        assertTrue(configure(0,0,"work/name","(I)V","p0").startsWith("ERROR:INVALID:"));
    }
    @Test void methodMetadataByteCapacityIsBoundedBeforeSnapshotEncoding() {
        // Use a 3-byte UTF-8 character (\u7c7b) to verify UTF-8 byte-length metadata accounting.
        String cls="\u7c7b".repeat(1000),descriptor="(L"+"a".repeat(4000)+";)V";
        assertTrue(ComplexityRuntime.control(3,ComplexityPayload.encodeCommand(new ComplexityPayload.Command(1,0,0,0,cls,"work",descriptor,"p0"))).startsWith("OK:"));
        for(int id=0;id<ComplexityPayload.MAX_METHODS;id++)CpuRecordingRuntime.registerMethod(id,cls,"work",descriptor);
        var snapshot=data();assertTrue(snapshot.methods.size()<ComplexityPayload.MAX_METHODS);
        assertEquals("METHOD_CAPACITY",snapshot.configs.get(0).coverage);
        assertTrue(snapshot.methods.stream().mapToLong(ComplexityPayload::methodBytes).sum()<=ComplexityPayload.MAX_METHOD_METADATA_BYTES);
        assertTrue(ComplexityRuntime.control(0,"").startsWith("ERROR:UNAVAILABLE:"));
    }
    @Test void fullConfigurationHistoryStillAllowsDeleteThenClearAndCreate() {
        assertTrue(configure(0,0,"work","(I)V","p0").startsWith("OK:1:1:"));
        for(int version=2;version<=ComplexityPayload.MAX_CONFIGS;version++)assertTrue(configure(1,version-1,"work","(I)V","p0").startsWith("OK:1:"+version+":"));
        assertTrue(configure(1,256,"work","(I)V","p0").startsWith("ERROR:CAPACITY:"));
        assertEquals(256,data().configs.size());
        assertTrue(ComplexityRuntime.control(3,ComplexityPayload.encodeCommand(new ComplexityPayload.Command(2,1,256,0,null,null,null,null))).endsWith(":deleted"));
        ComplexityRuntime.control(2,"");assertEquals(0,data().configs.size());
        assertTrue(configure(0,0,"work","(I)V","p0").startsWith("OK:2:257:"));
    }
}
