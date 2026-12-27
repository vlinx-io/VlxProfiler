package io.vlinx.profiler.protocol;
import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.nio.ByteBuffer;
import static org.junit.jupiter.api.Assertions.*;
class CallTracerDataTest {
    static CallTracerData sample() {
        var d=new CallTracerData();d.generation=3;d.lastSequence=2;d.methods.put(7,new CallTracerData.Method(7,"a.B","work","()V"));d.threads.put(9007199254740993L,"\u7ebf\u7a0b");
        d.events.add(new CallTracerData.Event(1,10,1,0,9007199254740993L,7,0,1,0));d.events.add(new CallTracerData.Event(2,20,1,0,9007199254740993L,7,0,2,1));return d;
    }
    @Test void roundTripPreservesLargeIdentifiers() {var d=sample();var v=CallTracerData.decode(d.encode());assertEquals(9007199254740993L,v.events.get(0).threadId);assertEquals("\u7ebf\u7a0b",v.threads.values().iterator().next());assertEquals(1,v.events.get(1).flags);}
    @Test void everyTruncationAndTrailingBytesAreRejected() {byte[] b=sample().encode();for(int i=0;i<b.length;i++){final byte[] t=Arrays.copyOf(b,i);assertThrows(IllegalArgumentException.class,()->CallTracerData.decode(t));}assertThrows(IllegalArgumentException.class,()->CallTracerData.decode(Arrays.copyOf(b,b.length+1)));}
    @Test void unknownVersionAndNegativeCountRejected() {byte[] b=sample().encode();ByteBuffer.wrap(b).putInt(4,2);assertThrows(IllegalArgumentException.class,()->CallTracerData.decode(b));byte[] bad=sample().encode();ByteBuffer.wrap(bad).putLong(8,-1);assertThrows(IllegalArgumentException.class,()->CallTracerData.decode(bad));}
    @Test void corruptCallIdentityPairAndClockAreRejected() {
        byte[] original=sample().encode();int start=original.length-2*56;
        for(int mutation=0;mutation<4;mutation++) {
            byte[] b=original.clone();ByteBuffer bytes=ByteBuffer.wrap(b);
            if(mutation==0)bytes.putLong(start+16,2); // enter callId differs from sequence
            if(mutation==1)bytes.putInt(start+56+44,1); // exit depth differs from entry
            if(mutation==2)bytes.putLong(start+56+8,9); // clock goes backwards
            if(mutation==3)bytes.putInt(start+56+52,3); // simultaneous synthetic/thrown flags
            assertThrows(IllegalArgumentException.class,()->CallTracerData.decode(b));
        }
    }
}
