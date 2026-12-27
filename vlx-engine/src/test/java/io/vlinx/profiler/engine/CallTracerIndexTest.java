package io.vlinx.profiler.engine;
import io.vlinx.profiler.protocol.CallTracerData;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class CallTracerIndexTest {
    private CallTracerIndex index() {
        var d=new CallTracerData();d.lastSequence=4;d.methods.put(1,new CallTracerData.Method(1,"a.B","f","()V"));d.threads.put(1L,"main");
        d.events.add(new CallTracerData.Event(1,10,1,0,1,1,0,1,0));d.events.add(new CallTracerData.Event(2,20,2,1,1,1,1,1,0));
        d.events.add(new CallTracerData.Event(3,30,2,1,1,1,1,2,1));d.events.add(new CallTracerData.Event(4,40,1,0,1,1,0,2,0));return new CallTracerIndex(d);
    }
    @Test void paginationFiltersAndSingleCallStack() {
        var i=index();var first=i.page(new CallTracerIndex.Filter(0,2,1L,1,"a.B","a",0,Long.MAX_VALUE));assertEquals(2,((List<?>)first.get("events")).size());assertEquals("2",first.get("next"));assertEquals(true,first.get("hasMore"));
        var d=i.detail(3);assertEquals(2,((List<?>)d.get("stack")).size());assertEquals("2",d.get("pairedSequence"));assertEquals("10",d.get("durationNanos"));assertEquals("2",d.get("previousInThread"));assertNull(i.detail(9));
        assertThrows(IllegalArgumentException.class,()->new CallTracerIndex.Filter(0,1001,null,null,null,null,0,5));
    }
    @Test void orderedCursorDoesNotSkipEventsAndRejectsUnknownOrder() {
        var i=index();var f=new CallTracerIndex.Filter(0,2,null,null,null,null,0,Long.MAX_VALUE,"duration","desc");
        var first=i.page(f);assertEquals("4",first.get("next"));
        var second=i.page(new CallTracerIndex.Filter(4,2,null,null,null,null,0,Long.MAX_VALUE,"duration","desc"));
        assertEquals(List.of("2","3"),((List<Map<String,Object>>)second.get("events")).stream().map(e->e.get("sequence")).toList());
        var reverse=i.page(new CallTracerIndex.Filter(0,2,null,null,null,null,0,Long.MAX_VALUE,"time","desc"));assertEquals("3",reverse.get("next"));
        assertEquals(false,second.get("hasMore"));assertEquals("4",second.get("windowSequence"));
        assertThrows(IllegalArgumentException.class,()->new CallTracerIndex.Filter(0,2,null,null,null,null,0,5,"unknown","asc"));
        assertThrows(IllegalArgumentException.class,()->i.page(new CallTracerIndex.Filter(99,2,null,null,null,null,0,Long.MAX_VALUE,"time","desc")));
    }
}
