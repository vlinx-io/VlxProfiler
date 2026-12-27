package io.vlinx.profiler.engine;

import io.vlinx.profiler.protocol.ProbeDetailsData;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProbeDetailsIndexTest {
    private ProbeDetailsData data() {
        var d=new ProbeDetailsData();d.grpcLastSequence=2;d.classLastSequence=2;
        d.grpc.add(new ProbeDetailsData.Grpc(1,1,10,9007199254740993L,4,3,1,2,3,0,7,4,0,false,"s/Run","OK"));
        d.grpc.add(new ProbeDetailsData.Grpc(2,2,11,4,3,4,1,2,4,3,6,4,3,true,"s/Run","ERROR"));
        d.classLoads.add(new ProbeDetailsData.ClassLoad(1,3,9,9,0,0,20,3,0,"a.B","LOADED",null));
        d.classLoads.add(new ProbeDetailsData.ClassLoad(2,4,9,9,0,0,30,1,0,"a.B","CACHE_HIT",null));return d;
    }
    private ProbeDetailsIndex.Filter filter(long after,int limit) {return new ProbeDetailsIndex.Filter(after,limit,null,null,null,null,null,null,Long.MIN_VALUE,Long.MAX_VALUE);}
    @Test void paginationKeepsIndependentCompletionCursorAndIntegerPrecision() {
        var index=new ProbeDetailsIndex(data());var page=index.page("grpc",filter(0,1));assertEquals(true,page.get("hasMore"));assertEquals("1",page.get("next"));
        assertEquals("9007199254740993",index.detail("grpc",1).get("durationNanos"));assertEquals("4",index.detail("grpc",1).get("sentMessages"));assertEquals("3",index.detail("grpc",1).get("receivedMessages"));
        assertEquals("2",index.page("grpc",filter(1,1)).get("next"));assertNull(index.detail("grpc",99));
    }
    @Test void analysisSeparatesCachedLoadingAndClientServerDirections() {
        var index=new ProbeDetailsIndex(data());var classRows=(List<?>)index.analysis("class-loading",filter(0,10)).get("groups");
        var row=(Map<?,?>)classRows.get(0);assertEquals("1",row.get("uncachedSuccess"));assertEquals("1",row.get("cacheHits"));
        var grpcRows=(List<?>)index.analysis("grpc",filter(0,10)).get("groups");assertEquals(2,grpcRows.size());
        assertEquals("1",((Map<?,?>)grpcRows.get(1)).get("nonOkCalls"));
    }
    @Test void filtersAndBoundariesAreAuthoritative() {
        var f=new ProbeDetailsIndex.Filter(0,10,"Run",null,null,"server",3,null,0,100);
        assertEquals(1,((List<?>)new ProbeDetailsIndex(data()).page("grpc",f).get("events")).size());
        assertThrows(IllegalArgumentException.class,()->filter(0,1001));assertThrows(IllegalArgumentException.class,()->new ProbeDetailsIndex(data()).page("unknown",f));
    }
}
