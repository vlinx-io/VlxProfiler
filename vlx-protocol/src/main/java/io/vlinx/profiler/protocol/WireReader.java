package io.vlinx.profiler.protocol;

import java.nio.charset.StandardCharsets;

/**
 * Java decoder for {@link WireFormat} binary payloads.
 *
 * <p>Complements the TypeScript decoder in {@code vlx-web/src/api/wire.ts}: server tests use
 * this reader to cross-check binary responses value-for-value against JSON, and
 * {@code tools/WireFormatCheck.java} uses it for standalone verification.
 *
 * <p>On construction, validates magic bytes and major version, then indexes the section
 * descriptor table. Unrecognized section IDs remain harmlessly skipped by byte length.
 */
public final class WireReader {

    private final byte[] data;
    private final int versionMajor;
    private final int versionMinor;
    private final int payloadType;
    private final int[] sectionIds;
    private final int[] sectionEncodings;
    private final int[] sectionOffsets;
    private final int[] sectionLengths;

    public WireReader(byte[] data) {
        this.data = data;
        if (data.length < WireFormat.HEADER_SIZE) {
            throw new IllegalArgumentException("Payload too short for header: " + data.length + " bytes");
        }
        if (data[0] != WireFormat.MAGIC_0 || data[1] != WireFormat.MAGIC_1
                || data[2] != WireFormat.MAGIC_2 || data[3] != WireFormat.MAGIC_3) {
            throw new IllegalArgumentException("Invalid magic bytes: expected VLXW header");
        }
        this.versionMajor = data[4] & 0xFF;
        this.versionMinor = data[5] & 0xFF;
        if (versionMajor != WireFormat.VERSION_MAJOR) {
            // Fail fast on major version mismatch rather than rendering silently corrupted data.
            throw new IllegalArgumentException("Version mismatch: payload is " + versionMajor + "."
                    + versionMinor + ", expected major version " + WireFormat.VERSION_MAJOR);
        }
        this.payloadType = u16(6);
        int count = u32(8);
        if (count < 0 || count > 4096) {
            throw new IllegalArgumentException("Invalid section count: " + count);
        }
        this.sectionIds = new int[count];
        this.sectionEncodings = new int[count];
        this.sectionOffsets = new int[count];
        this.sectionLengths = new int[count];

        int tableEnd = WireFormat.HEADER_SIZE + WireFormat.SECTION_ENTRY_SIZE * count;
        if (tableEnd > data.length) {
            throw new IllegalArgumentException("Section descriptor table exceeds payload bounds");
        }
        int body = tableEnd;
        for (int i = 0; i < count; i++) {
            int p = WireFormat.HEADER_SIZE + WireFormat.SECTION_ENTRY_SIZE * i;
            sectionIds[i] = u32(p);
            sectionEncodings[i] = u32(p + 4);
            int len = u32(p + 8);
            if (len < 0 || body + len > data.length) {
                throw new IllegalArgumentException("Section " + i + " exceeds payload bounds: declared " + len + " bytes");
            }
            sectionOffsets[i] = body;
            sectionLengths[i] = len;
            body += len;
        }
    }

    public int versionMajor() {
        return versionMajor;
    }

    public int versionMinor() {
        return versionMinor;
    }

    public int payloadType() {
        return payloadType;
    }

    public int sectionCount() {
        return sectionIds.length;
    }

    public int sectionIdAt(int i) {
        return sectionIds[i];
    }

    public boolean has(int sectionId) {
        return indexOf(sectionId) >= 0;
    }

    /** Reads a 64-bit little-endian scalar section; throws if the section is absent. */
    public long u64(int sectionId) {
        int i = require(sectionId, WireFormat.ENC_U64);
        int p = sectionOffsets[i];
        long v = 0;
        for (int k = 0; k < 8; k++) {
            v |= (long) (data[p + k] & 0xFF) << (k * 8);
        }
        return v;
    }

    /** Reads a boolean scalar section. */
    public boolean bool(int sectionId) {
        int i = require(sectionId, WireFormat.ENC_BOOL);
        return data[sectionOffsets[i]] != 0;
    }

    /** Reads a UTF-8 string pool section. */
    public String[] strings(int sectionId) {
        int i = require(sectionId, WireFormat.ENC_STRINGS);
        int[] pos = {sectionOffsets[i]};
        int end = sectionOffsets[i] + sectionLengths[i];
        int n = (int) VarInt.readUnsigned(data, pos);
        String[] out = new String[n];
        for (int k = 0; k < n; k++) {
            int len = (int) VarInt.readUnsigned(data, pos);
            if (pos[0] + len > end) {
                throw new IllegalArgumentException("String pool entry " + k + " exceeds section bounds");
            }
            out[k] = new String(data, pos[0], len, StandardCharsets.UTF_8);
            pos[0] += len;
        }
        return out;
    }

    /** Reads an integer column section (decoding zigzag automatically for {@link WireFormat#ENC_ZVARINT}). */
    public long[] column(int sectionId) {
        int i = indexOf(sectionId);
        if (i < 0) {
            throw new IllegalArgumentException("Missing section " + sectionId);
        }
        int enc = sectionEncodings[i];
        if (enc != WireFormat.ENC_UVARINT && enc != WireFormat.ENC_ZVARINT) {
            throw new IllegalArgumentException("Section " + sectionId + " is not an integer column (encoding " + enc + ")");
        }
        boolean zigzag = enc == WireFormat.ENC_ZVARINT;
        int[] pos = {sectionOffsets[i]};
        int end = sectionOffsets[i] + sectionLengths[i];
        int n = (int) VarInt.readUnsigned(data, pos);
        long[] out = new long[n];
        for (int k = 0; k < n; k++) {
            if (pos[0] >= end) {
                throw new IllegalArgumentException("Section " + sectionId + " truncated at element " + k);
            }
            long v = VarInt.readUnsigned(data, pos);
            out[k] = zigzag ? VarInt.zigzagDecode(v) : v;
        }
        if (pos[0] != end) {
            throw new IllegalArgumentException("Section " + sectionId + " has " + (end - pos[0]) + " trailing unread bytes");
        }
        return out;
    }

    private int indexOf(int sectionId) {
        for (int i = 0; i < sectionIds.length; i++) {
            if (sectionIds[i] == sectionId) {
                return i;
            }
        }
        return -1;
    }

    private int require(int sectionId, int encoding) {
        int i = indexOf(sectionId);
        if (i < 0) {
            throw new IllegalArgumentException("Missing section " + sectionId);
        }
        if (sectionEncodings[i] != encoding) {
            throw new IllegalArgumentException("Section " + sectionId + " has encoding " + sectionEncodings[i]
                    + ", expected " + encoding);
        }
        return i;
    }

    private int u16(int p) {
        return (data[p] & 0xFF) | ((data[p + 1] & 0xFF) << 8);
    }

    private int u32(int p) {
        return (data[p] & 0xFF) | ((data[p + 1] & 0xFF) << 8)
                | ((data[p + 2] & 0xFF) << 16) | ((data[p + 3] & 0xFF) << 24);
    }
}
