package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.boot.BootProbeRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ClassLoadingBootstrapSafetyTest {
    private static class Sink implements io.vlinx.profiler.boot.BootProbeSink {
        public long onEnter(int id,int type,String p) { return 0; }
        public long onEnterObject(int id,int type,Object o) { return 0; }
        public long onEnterAttached(int id,int type,Object o) { return 0; }
        public void onExit(int id,int type,long token,boolean threw) { }
        public void onAttachPayload(int id,Object target,String p) { }
        public void onAttachPayloadObject(int id,Object target,Object first,Object second) { }
    }
    @AfterEach void restore() { BootProbeRuntime.setClassLoadingRecording(false); BootProbeRuntime.setSink(null); }
    @Test void forwardingRecursionIsSuppressedAndGuardIsRestored() {
        int[] calls={0};
        BootProbeRuntime.setSink(new Sink() {
            @Override public long onClassLoadEnter(Object loader,String name,boolean cached) {
                calls[0]++;
                assertEquals(0,BootProbeRuntime.onClassLoadEnter(loader,name,cached));
                return calls[0];
            }
        });
        BootProbeRuntime.setClassLoadingRecording(true);
        assertEquals(1,BootProbeRuntime.onClassLoadEnter(null,"fixture.One",false));
        assertEquals(2,BootProbeRuntime.onClassLoadEnter(null,"fixture.Two",false));
    }
    @Test void disabledAndProfilerClassesDoNotEnterSink() {
        BootProbeRuntime.setSink(new Sink() {
            @Override public long onClassLoadEnter(Object loader,String name,boolean cached) { fail("unexpected collection"); return 1; }
        });
        BootProbeRuntime.setClassLoadingRecording(false);
        assertEquals(0,BootProbeRuntime.onClassLoadEnter(null,"fixture.One",false));
        BootProbeRuntime.setClassLoadingRecording(true);
        assertEquals(0,BootProbeRuntime.onClassLoadEnter(null,"io.vlinx.profiler.agent.probe.Fixture",false));
        assertFalse(BootstrapWhitelist.coversClass("java/lang/ClassLoader"));
        assertFalse(BootstrapWhitelist.coversClass("jdk/internal/loader/BuiltinClassLoader"));
    }
    @Test void collectionFailureDoesNotEscapeOrPoisonNextEntry() {
        int[] calls={0};
        BootProbeRuntime.setSink(new Sink() {
            @Override public long onClassLoadEnter(Object loader,String name,boolean cached) {
                if(calls[0]++==0) throw new LinkageError("simulated collector failure");
                return 7;
            }
        });
        BootProbeRuntime.setClassLoadingRecording(true);
        assertEquals(0,BootProbeRuntime.onClassLoadEnter(null,"fixture.One",false));
        assertEquals(7,BootProbeRuntime.onClassLoadEnter(null,"fixture.Two",false));
    }
}
