package io.vlinx.profiler.snapshot.phd;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Builds synthetic OpenJ9 PHD files as controlled inputs for {@link PhdImporter} unit tests.
 *
 * <p>Real format fidelity against OpenJ9 dumps is verified via {@code tools/phd_import_check.py}.
 * This builder serves two complementary purposes: running unit tests on hosts without IBM Semeru
 * installed, and synthesizing edge cases that never appear in healthy dumps (truncated streams,
 * unknown record tags, unreferenced orphan objects, and negative array class instance-size words).
 *
 * <p>For simplicity, long records encode address gaps and reference deltas at width code 3
 * (8 bytes); short object records use width code 1 (2-byte {@code short}, their widest option).
 */
final class PhdBuilder {

    static final int PRIM_BOOLEAN = 0;
    static final int PRIM_CHAR = 1;
    static final int PRIM_FLOAT = 2;
    static final int PRIM_DOUBLE = 3;
    static final int PRIM_BYTE = 4;
    static final int PRIM_SHORT = 5;
    static final int PRIM_INT = 6;
    static final int PRIM_LONG = 7;

    /** Width code 3 corresponds to 8-byte signed values. */
    private static final int WIDE = 3;

    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private final DataOutputStream out = new DataOutputStream(body);

    private int version = 6;
    private int flags = 1 | 4;                 // 64-bit word size + IBM J9 VM flag
    private String jvmVersion = "JRE 21 synthetic (build test)";

    /** Heap address of the previous emitted object record, used to compute 32-bit word gaps. */
    private long previousAddress;

    /** Mirrors the reader's 4-slot ring class cache so short object records emit valid cache indices. */
    private final long[] classCache = new long[4];
    private int cachePos;

    PhdBuilder version(int version) {
        this.version = version;
        return this;
    }

    PhdBuilder flags(int flags) {
        this.flags = flags;
        return this;
    }

    // ---- Record emitters ----

    /** Emits a {@code TAG_CLASS} record, which also defines the class object itself on the heap. */
    void classRecord(long address, long superAddress, int instanceSize, String name,
                     long... staticRefs) {
        write(() -> {
            out.writeByte(PhdTags.TAG_CLASS);
            out.writeByte((WIDE << 6) | (WIDE << 4));      // 8-byte gap and static ref deltas, no hash
            out.writeLong(gap(address));
            out.writeInt(instanceSize);
            out.writeLong(superAddress);
            byte[] utf = name.getBytes(StandardCharsets.UTF_8);
            out.writeShort(utf.length);
            out.write(utf);
            out.writeInt(staticRefs.length);
            for (long ref : staticRefs) {
                out.writeLong(delta(address, ref));
            }
        });
    }

    /** Emits a long object record and inserts {@code classAddress} into the 4-slot class cache. */
    void object(long address, long classAddress, long... refs) {
        write(() -> {
            out.writeByte(PhdTags.TAG_LONG_OBJECT);
            out.writeByte((WIDE << 6) | (WIDE << 4));
            out.writeLong(gap(address));
            out.writeLong(classAddress);
            out.writeInt(refs.length);
            for (long ref : refs) {
                out.writeLong(delta(address, ref));
            }
        });
        classCache[cachePos] = classAddress;
        cachePos = (cachePos + 1) % 4;
    }

    /**
     * Emits a short object record referencing {@code classAddress} by its 4-slot class cache index.
     *
     * <p>{@code classAddress} must already reside in {@link #classCache} from a prior {@link #object}
     * call, verifying that builder and importer follow identical ring-buffer eviction order.
     */
    void shortObject(long address, long classAddress, long... refs) {
        int index = -1;
        for (int i = 0; i < classCache.length; i++) {
            if (classCache[i] == classAddress) {
                index = i;
            }
        }
        if (index < 0) {
            throw new AssertionError("Class 0x" + Long.toHexString(classAddress)
                    + " is not in the class cache; emit a long object record for it first.");
        }
        if (refs.length > 3) {
            throw new AssertionError("Short object record supports at most 3 references, got " + refs.length);
        }
        final int cacheIndex = index;
        write(() -> {
            // Bit layout: [7]=1 (short), [6..5]=cacheIndex, [4..3]=refCount, [2]=gapWidth(short), [1..0]=refWidth(short)
            out.writeByte(0x80 | (cacheIndex << 5) | (refs.length << 3) | (1 << 2) | 1);
            out.writeShort((short) gap(address));
            for (long ref : refs) {
                out.writeShort((short) delta(address, ref));
            }
        });
    }

    /** Emits a primitive array record; {@code sizeBytes} is the actual shallow heap size in bytes. */
    void primitiveArray(long address, int elementType, int length, int sizeBytes) {
        write(() -> {
            out.writeByte(PhdTags.MASK_PRIMITIVE_ARRAY | (elementType << 2) | WIDE);
            out.writeLong(gap(address));
            out.writeLong(length);
            out.writeInt(sizeBytes / 4);
        });
    }

    /**
     * Emits a version-6 object array record.
     *
     * <p>{@code elementClassAddress} is the <b>element</b> class address rather than the array
     * class address, matching OpenJ9 PHD semantics.
     */
    void objectArray(long address, long elementClassAddress, int trueLength, int sizeBytes,
                     long... refs) {
        write(() -> {
            out.writeByte(PhdTags.TAG_OBJECT_ARRAY);
            out.writeByte((WIDE << 6) | (WIDE << 4));
            out.writeLong(gap(address));
            out.writeLong(elementClassAddress);
            out.writeInt(refs.length);
            for (long ref : refs) {
                out.writeLong(delta(address, ref));
            }
            out.writeInt(trueLength);
            out.writeInt(sizeBytes / 4);
        });
    }

    /** Appends a raw byte to the body stream to simulate unknown record tags. */
    void rawByte(int value) {
        write(() -> out.writeByte(value));
    }

    // ---- File output ----

    Path write(Path path) throws IOException {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        DataOutputStream head = new DataOutputStream(file);
        byte[] magic = PhdTags.MAGIC.getBytes(StandardCharsets.UTF_8);
        head.writeShort(magic.length);
        head.write(magic);
        head.writeInt(version);
        head.writeInt(flags);
        head.writeByte(PhdTags.HEADER_START);
        head.writeByte(PhdTags.HEADER_JVM_VERSION);
        byte[] jvm = jvmVersion.getBytes(StandardCharsets.UTF_8);
        head.writeShort(jvm.length);
        head.write(jvm);
        head.writeByte(PhdTags.HEADER_END);
        head.writeByte(PhdTags.BODY_START);
        head.write(body.toByteArray());
        head.writeByte(PhdTags.TAG_END);
        Files.write(path, file.toByteArray());
        return path;
    }

    /** Writes the PHD stream without a trailing {@link PhdTags#TAG_END} to test truncation detection. */
    Path writeWithoutEndTag(Path path) throws IOException {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        DataOutputStream head = new DataOutputStream(file);
        byte[] magic = PhdTags.MAGIC.getBytes(StandardCharsets.UTF_8);
        head.writeShort(magic.length);
        head.write(magic);
        head.writeInt(version);
        head.writeInt(flags);
        head.writeByte(PhdTags.HEADER_START);
        head.writeByte(PhdTags.HEADER_END);
        head.writeByte(PhdTags.BODY_START);
        head.write(body.toByteArray());
        Files.write(path, file.toByteArray());
        return path;
    }

    // ---- Helpers ----

    private interface Emit {
        void run() throws IOException;
    }

    private void write(Emit emit) {
        try {
            emit.run();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** Signed address delta from the previous object in 32-bit words. */
    private long gap(long address) {
        long words = (address - previousAddress) / 4;
        previousAddress = address;
        return words;
    }

    /** Signed reference delta from {@code self} to {@code target} in 32-bit words. */
    private static long delta(long self, long target) {
        return (target - self) / 4;
    }
}
