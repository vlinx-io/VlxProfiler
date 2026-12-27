package io.vlinx.profiler.protocol;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-trip and validation tests for {@link WireWriter} and {@link WireReader}.
 *
 * <p>Server-side integration tests compare binary responses value-for-value against JSON; these
 * unit tests cover format boundary values, string pool deduplication and rehashing, version
 * mismatch rejection, missing section errors, and truncated payloads.
 */
class WireFormatTest {

    @Test
    void unsignedAndSignedVarintColumnsRoundTrip() {
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_CALL_TREE);
        int col = w.uvarintColumn(WireFormat.SEC_NODE_TOTAL, 8);
        long[] values = {0, 1, 127, 128, 16383, 16384, 1L << 31, Long.MAX_VALUE};
        for (long v : values) {
            w.push(col, v);
        }
        int signed = w.zvarintColumn(WireFormat.SEC_NODE_PARENT, 6);
        long[] signedValues = {-1, 0, 1, -1000000, Integer.MAX_VALUE, Long.MIN_VALUE};
        for (long v : signedValues) {
            w.push(signed, v);
        }
        WireReader r = new WireReader(w.toByteArray());
        assertArrayEquals(values, r.column(WireFormat.SEC_NODE_TOTAL));
        assertArrayEquals(signedValues, r.column(WireFormat.SEC_NODE_PARENT));
    }

    @Test
    void scalarSectionsRoundTrip() {
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_FLAME);
        w.u64(WireFormat.SEC_TOTAL_WEIGHT, 5_230_000_000L);
        w.u64(WireFormat.SEC_MAX_DEPTH, 24);
        w.bool(WireFormat.SEC_FILTERED, true);
        w.bool(WireFormat.SEC_VIEW_FILTERED, false);
        WireReader r = new WireReader(w.toByteArray());
        assertEquals(WireFormat.PAYLOAD_FLAME, r.payloadType());
        assertEquals(5_230_000_000L, r.u64(WireFormat.SEC_TOTAL_WEIGHT));
        assertEquals(24, r.u64(WireFormat.SEC_MAX_DEPTH));
        assertTrue(r.bool(WireFormat.SEC_FILTERED));
        assertFalse(r.bool(WireFormat.SEC_VIEW_FILTERED));
    }

    @Test
    void duplicateStringsInternToSameIndex() {
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_CALL_TREE);
        int a = w.intern("com.example.Foo.bar");
        int b = w.intern("com.example.Foo.baz");
        int again = w.intern("com.example.Foo.bar");
        assertEquals(a, again, "Identical strings must resolve to the same pool index");
        assertEquals(0, a);
        assertEquals(1, b);
        WireReader r = new WireReader(w.toByteArray());
        assertArrayEquals(new String[]{"com.example.Foo.bar", "com.example.Foo.baz"},
                r.strings(WireFormat.SEC_STRINGS));
    }

    @Test
    void multiByteUtf8AndEmptyStringsRoundTrip() {
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_FLAME);
        w.intern("");
        w.intern("\u5168\u90e8");
        w.intern("\u8868\u60c5\ud83d\udd25\u4e5f\u4e0d\u80fd\u574f");
        w.intern(null);
        WireReader r = new WireReader(w.toByteArray());
        // null is normalized to empty string and deduplicated against the first "" entry.
        assertArrayEquals(new String[]{"", "\u5168\u90e8", "\u8868\u60c5\ud83d\udd25\u4e5f\u4e0d\u80fd\u574f"},
                r.strings(WireFormat.SEC_STRINGS));
    }

    @Test
    void stringPoolPreservesInsertionOrderAcrossRehash() {
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_CALL_TREE);
        int n = 5000;
        for (int i = 0; i < n; i++) {
            // Long shared prefix exercises hash spreading and open-addressing probe chains.
            assertEquals(i, w.intern("com.example.service.Handler" + i + ".invoke"));
        }
        String[] pool = new WireReader(w.toByteArray()).strings(WireFormat.SEC_STRINGS);
        assertEquals(n, pool.length);
        for (int i = 0; i < n; i++) {
            assertEquals("com.example.service.Handler" + i + ".invoke", pool[i]);
        }
    }

    @Test
    void emptyColumnRoundTripsAsEmptyArray() {
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_CALL_TREE);
        w.uvarintColumn(WireFormat.SEC_NODE_TOTAL, 0);
        WireReader r = new WireReader(w.toByteArray());
        assertEquals(0, r.column(WireFormat.SEC_NODE_TOTAL).length);
    }

    @Test
    void headerUsesLittleEndianAndIncludesVersion() {
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_FLAME);
        byte[] out = w.toByteArray();
        assertEquals('V', out[0]);
        assertEquals('L', out[1]);
        assertEquals('X', out[2]);
        assertEquals('W', out[3]);
        assertEquals(WireFormat.VERSION_MAJOR, out[4]);
        assertEquals(WireFormat.VERSION_MINOR, out[5]);
        // Payload type 2 in little-endian puts the low byte first.
        assertEquals(2, out[6]);
        assertEquals(0, out[7]);
    }

    @Test
    void invalidMagicThrowsException() {
        byte[] junk = new byte[64];
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new WireReader(junk));
        assertTrue(e.getMessage().toLowerCase().contains("magic"), e.getMessage());
    }

    @Test
    void incompatibleMajorVersionThrowsException() {
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_CALL_TREE);
        w.u64(WireFormat.SEC_TOTAL_WEIGHT, 7);
        byte[] out = w.toByteArray();
        out[4] = (byte) (WireFormat.VERSION_MAJOR + 1);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new WireReader(out));
        assertTrue(e.getMessage().contains("Version mismatch"), e.getMessage());
    }

    @Test
    void missingSectionThrowsExceptionInsteadOfReturningZero() {
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_CALL_TREE);
        w.u64(WireFormat.SEC_TOTAL_WEIGHT, 7);
        WireReader r = new WireReader(w.toByteArray());
        assertFalse(r.has(WireFormat.SEC_NODE_TOTAL));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> r.column(WireFormat.SEC_NODE_TOTAL));
        assertTrue(e.getMessage().contains("Missing section"), e.getMessage());
    }

    @Test
    void truncatedPayloadThrowsException() {
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_CALL_TREE);
        int col = w.uvarintColumn(WireFormat.SEC_NODE_TOTAL, 4);
        for (int i = 0; i < 100; i++) {
            w.push(col, 1000000 + i);
        }
        byte[] full = w.toByteArray();
        byte[] cut = new byte[full.length - 10];
        System.arraycopy(full, 0, cut, 0, cut.length);
        assertThrows(IllegalArgumentException.class, () -> new WireReader(cut));
    }
}
