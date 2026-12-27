package io.vlinx.profiler.agent.probe;

import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import static org.junit.jupiter.api.Assertions.*;

class ClassLoadingRuntimeTest {
    @BeforeEach void setup() { ClassLoadingRuntime.configure(false,ClassLoadingRuntime.capacity(),""); ClassLoadingRuntime.clear(); ClassLoadingRuntime.configure(true,10_000,""); }
    @AfterEach void finish() { ClassLoadingRuntime.configure(false,ClassLoadingRuntime.capacity(),""); ClassLoadingRuntime.setSink(null); ClassLoadingRuntime.clear(); }
    @Test void cacheFailureDelegationAndSameLoaderWrapperHaveDistinctSemantics() {
        ClassLoader first=new ClassLoader() {},parent=first.getParent();
        long outer=ClassLoadingRuntime.enter(first,"java.lang.String",false);
        assertEquals(0,ClassLoadingRuntime.enter(first,"java.lang.String",false));
        long child=ClassLoadingRuntime.enter(parent,"java.lang.String",true);
        ClassLoadingRuntime.exit(child,String.class,null); ClassLoadingRuntime.exit(outer,String.class,null);
        long failed=ClassLoadingRuntime.enter(first,"missing.Type",false);
        ClassLoadingRuntime.exit(failed,null,new ClassNotFoundException("not recorded"));
        List<ClassLoadingRuntime.Event> events=ClassLoadingRuntime.query(0,10,"",-1);
        assertEquals(3,events.size()); assertEquals("CACHE_HIT",events.get(0).outcome); assertEquals(outer,events.get(0).parentEventId);
        assertEquals("LOADED",events.get(1).outcome); assertEquals(0,events.get(1).definingLoaderId);
        assertEquals("FAILED",events.get(2).outcome); assertEquals("java.lang.ClassNotFoundException",events.get(2).errorType);
        for(ClassLoadingRuntime.Event e:events) assertTrue(e.durationNanos>=0);
    }
    @Test void stoppingDuringLoadStillUnwindsStack() {
        Object loader=new Object(); long token=ClassLoadingRuntime.enter(loader,"a.One",false);
        ClassLoadingRuntime.configure(false,ClassLoadingRuntime.capacity(),""); ClassLoadingRuntime.exit(token,String.class,null);
        assertEquals(0,ClassLoadingRuntime.enter(loader,"a.Two",false));
        ClassLoadingRuntime.configure(true,ClassLoadingRuntime.capacity(),"");
        long next=ClassLoadingRuntime.enter(loader,"a.Two",true); ClassLoadingRuntime.exit(next,String.class,null);
        assertEquals(0,ClassLoadingRuntime.query(1,10,"",-1).get(0).depth);
    }
    @Test void capacityIsBoundedAndReported() {
        ClassLoadingRuntime.configure(false,ClassLoadingRuntime.capacity(),""); ClassLoadingRuntime.clear(); ClassLoadingRuntime.configure(true,2,"");
        for(int i=0;i<10;i++) { long token=ClassLoadingRuntime.enter(null,"a.M"+i,false); ClassLoadingRuntime.exit(token,String.class,null); }
        assertEquals(2,ClassLoadingRuntime.query(0,100,"",-1).size()); assertEquals(8,ClassLoadingRuntime.dropped());
    }
    @Test void loaderIdentityDoesNotPreventCollection() throws Exception {
        URLClassLoader loader=new URLClassLoader(new URL[0],null);
        long token=ClassLoadingRuntime.enter(loader,"java.lang.String",false); ClassLoadingRuntime.exit(token,String.class,null);
        WeakReference<ClassLoader> weak=new WeakReference<>(loader); loader.close(); loader=null;
        for(int i=0;i<60 && weak.get()!=null;i++) { System.gc(); Thread.sleep(20); }
        assertNull(weak.get()); ClassLoadingRuntime.loaderCount();
        assertEquals(1,ClassLoadingRuntime.query(0,10,"java.lang.String",-1).size());
    }
}
