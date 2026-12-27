package io.vlinx.profiler.protocol;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

class ProbeDetailsDataTest {
    private ProbeDetailsData sample() {
        var d=new ProbeDetailsData();d.classAvailable=true;d.classUnavailableReason="";d.classLastSequence=1;d.grpcLastSequence=2;
        d.grpc.add(new ProbeDetailsData.Grpc(2,10,1,50,4,3,1,2,3,4,9,4,3,false,"service.Service/Run","ERROR"));
        d.classLoads.add(new ProbeDetailsData.ClassLoad(1,11,5,5,0,0,3,10,0,"a.B","LOADED",null));return d;
    }
    @Test void roundTripPreservesFullNameDirectionalCountsAndLoadingFacts() {
        var d=ProbeDetailsData.decode(sample().encode());var g=d.grpc.get(0);assertEquals("service.Service/Run",g.methodFullName);
        assertEquals(4,g.sentMessages);assertEquals(3,g.receivedMessages);assertEquals(3,g.statusCode);assertEquals("ERROR",g.terminalState);
        assertEquals(5,d.classLoads.get(0).loaderId);assertEquals("LOADED",d.classLoads.get(0).outcome);
    }
    @Test void rejectsTruncationTrailingBytesVersionAndBadState() {
        byte[] bytes=sample().encode();assertThrows(IllegalArgumentException.class,()->ProbeDetailsData.validate(Arrays.copyOf(bytes,bytes.length-1)));
        assertThrows(IllegalArgumentException.class,()->ProbeDetailsData.validate(Arrays.copyOf(bytes,bytes.length+1)));
        bytes[7]=2;assertThrows(IllegalArgumentException.class,()->ProbeDetailsData.validate(bytes));
        var d=sample();d.grpc.clear();d.grpc.add(new ProbeDetailsData.Grpc(2,10,1,0,0,0,0,0,0,0,9,4,0,false,"s/m","ERROR"));
        assertThrows(IllegalArgumentException.class,()->ProbeDetailsData.decode(d.encode()));
    }
    @Test void dictionaryOverflowOmitsWholeRecordsAndReportsExportLoss() {
        var d=new ProbeDetailsData();d.grpcLastSequence=3000;
        for(int i=1;i<=3000;i++)d.grpc.add(new ProbeDetailsData.Grpc(i,i,0,1,0,0,0,0,0,0,0,0,0,false,"s/"+i+"x".repeat(4000),"OK"));
        byte[] body=d.encode();var read=ProbeDetailsData.decode(body);assertTrue(body.length<ProbeDetailsData.MAX_BYTES);
        assertTrue(read.payloadDropped>0);assertEquals(3000,read.payloadDropped+read.grpc.size());
    }
    @Test void signedMonotonicClockAndMissingOptionalNameRemainExplicit() {
        var d=new ProbeDetailsData();d.grpcLastSequence=1;
        d.grpc.add(new ProbeDetailsData.Grpc(1,1,-99,1,0,0,0,0,0,0,0,0,1,false,null,"CANCELLED"));
        var g=ProbeDetailsData.decode(d.encode()).grpc.get(0);assertEquals(-99,g.startNanos);assertNull(g.methodFullName);
    }
    @Test void rejectsDuplicateTerminalIdentityEvenWhenSequencesDiffer() {
        var d=sample();d.grpc.add(new ProbeDetailsData.Grpc(3,10,1,1,0,0,0,0,0,0,9,0,0,false,"s/m","OK"));d.grpcLastSequence=3;
        assertThrows(IllegalArgumentException.class,()->ProbeDetailsData.decode(d.encode()));
    }

}
