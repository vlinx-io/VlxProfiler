package io.vlinx.profiler.protocol.complexity;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.nio.ByteBuffer;
import static org.junit.jupiter.api.Assertions.*;
class ComplexityPayloadTest {
    static ComplexityPayload.Data valid() {
        var c=new ComplexityPayload.Config(1,4,true,"a.B","work","(J)V","p0","OK:1");
        var m=new ComplexityPayload.Method(7,"a.B","work","(J)V");
        var s=new ComplexityPayload.Sample(1,2,1,4,7,9007199254740993L,3,Long.MAX_VALUE,9,1,true);
        return new ComplexityPayload.Data(true,false,3,1,8,1,1,0,0,1,0,0,List.of(c),List.of(m),List.of(s));
    }
    @Test void roundTripRetainsPreciseMetadataAndSamples() {
        var bytes=ComplexityPayload.encode(valid());var data=ComplexityPayload.decode(bytes);
        assertEquals(Long.MAX_VALUE,data.samples.get(0).n);assertEquals(9007199254740993L,data.samples.get(0).threadId);
        assertTrue(data.samples.get(0).exceptional);assertEquals("(J)V",data.configs.get(0).descriptor);
        assertArrayEquals(bytes,ComplexityPayload.encode(data));ComplexityPayload.validate(bytes);
    }
    @Test void rejectsTruncationTailVersionAndCounts() {
        byte[] bytes=ComplexityPayload.encode(valid());
        for(int length=0;length<bytes.length;length++){final int n=length;assertThrows(IllegalArgumentException.class,()->ComplexityPayload.decode(Arrays.copyOf(bytes,n)),"length="+n);}
        assertThrows(IllegalArgumentException.class,()->ComplexityPayload.decode(Arrays.copyOf(bytes,bytes.length+1)));
        byte[] changed=bytes.clone();changed[7]=2;byte[] version=changed;assertThrows(IllegalArgumentException.class,()->ComplexityPayload.decode(version));
        changed=bytes.clone();ByteBuffer.wrap(changed).putInt(82,Integer.MAX_VALUE);byte[] count=changed;assertThrows(IllegalArgumentException.class,()->ComplexityPayload.decode(count));
        changed=bytes.clone();changed[8]=2;byte[] flag=changed;assertThrows(IllegalArgumentException.class,()->ComplexityPayload.decode(flag));
    }
    @Test void rejectsBrokenSampleAssociationsAndStatistics() {
        var d=valid();var bad=new ComplexityPayload.Sample(1,2,1,5,7,1,0,0,1,1,false);
        assertThrows(IllegalArgumentException.class,()->ComplexityPayload.encode(new ComplexityPayload.Data(true,false,3,1,8,1,1,0,0,0,0,0,d.configs,d.methods,List.of(bad))));
        assertThrows(IllegalArgumentException.class,()->ComplexityPayload.encode(new ComplexityPayload.Data(true,false,3,2,8,1,1,0,0,0,0,0,d.configs,d.methods,d.samples)));
        assertThrows(IllegalArgumentException.class,()->ComplexityPayload.encode(new ComplexityPayload.Data(false,true,3,1,8,1,1,0,0,0,0,0,d.configs,d.methods,d.samples)));
    }
    @Test void commandRoundTripAndBounds() {
        var c=new ComplexityPayload.Command(1,0,0,0,"a.B","work","(I)V","p0*2");
        var result=ComplexityPayload.decodeCommand(ComplexityPayload.encodeCommand(c));assertEquals(c.expression,result.expression);
        assertThrows(IllegalArgumentException.class,()->ComplexityPayload.decodeCommand("not-base64"));
        assertThrows(IllegalArgumentException.class,()->ComplexityPayload.encodeCommand(new ComplexityPayload.Command(3,0,0,0,null,null,null,null)));
        assertThrows(IllegalArgumentException.class,()->ComplexityPayload.encodeCommand(new ComplexityPayload.Command(1,0,0,0,"a\nB","work","(I)V","p0")));
        assertThrows(IllegalArgumentException.class,()->ComplexityPayload.encodeCommand(new ComplexityPayload.Command(1,0,0,0,"a\ud800B","work","(I)V","p0")));
    }
}
