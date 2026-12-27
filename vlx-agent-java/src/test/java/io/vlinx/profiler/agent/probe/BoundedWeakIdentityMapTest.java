package io.vlinx.profiler.agent.probe;

import java.lang.ref.WeakReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BoundedWeakIdentityMapTest {
    /** Once GC clears a weak key, size() must drop immediately without waiting for ReferenceQueue delivery. */
    @Test void collectedKeyLeavesSizeAtOnce() throws Exception {
        BoundedWeakIdentityMap<Long> map=new BoundedWeakIdentityMap<>(10);
        Object key=new Object(); WeakReference<Object> probe=new WeakReference<>(key);
        assertTrue(map.put(key,1L)); assertEquals(1,map.size());
        key=null;
        long deadline=System.nanoTime()+5_000_000_000L;
        while(probe.get()!=null && System.nanoTime()<deadline) { System.gc(); Thread.sleep(10); }
        assertNull(probe.get(),"key not collected");
        assertEquals(0,map.size());
    }
    @Test void collectedKeysFreeCapacity() throws Exception {
        BoundedWeakIdentityMap<Long> map=new BoundedWeakIdentityMap<>(1);
        Object key=new Object(); WeakReference<Object> probe=new WeakReference<>(key);
        assertTrue(map.put(key,1L)); assertFalse(map.put(new Object(),2L)); assertEquals(1,map.rejected());
        key=null;
        long deadline=System.nanoTime()+5_000_000_000L;
        while(probe.get()!=null && System.nanoTime()<deadline) { System.gc(); Thread.sleep(10); }
        assertNull(probe.get(),"key not collected");
        Object next=new Object();
        assertTrue(map.put(next,3L)); assertEquals(3L,map.get(next));
    }
}
