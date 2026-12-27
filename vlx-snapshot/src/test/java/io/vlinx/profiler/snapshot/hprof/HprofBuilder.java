package io.vlinx.profiler.snapshot.hprof;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds synthetic binary HPROF files as controlled inputs for {@link HprofImporter} unit tests.
 *
 * <p>Real {@code jmap} heap dumps are several megabytes even for trivial programs and contain
 * JDK-dependent object graphs, making it difficult to construct isolated edge cases (such as a
 * {@code SoftReference} retaining a specific byte array). Synthetic HPROF files remain compact and
 * deterministic down to every byte.
 */
final class HprofBuilder {

    static final int TYPE_OBJECT = 2;
    static final int TYPE_INT = 10;
    static final int TYPE_BYTE = 8;

    private final Map<String, Long> stringIds = new LinkedHashMap<>();
    private final List<byte[]> records = new ArrayList<>();
    private final ByteArrayOutputStream heap = new ByteArrayOutputStream();
    private final DataOutputStream heapOut = new DataOutputStream(heap);
    private long nextStringId = 1;
    private int nextClassSerial = 1;

    long stringId(String text) {
        Long existing = stringIds.get(text);
        if (existing != null) {
            return existing;
        }
        long id = nextStringId++;
        stringIds.put(text, id);
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(body);
        try {
            out.writeLong(id);
            out.write(bytes);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        records.add(record(0x01, body.toByteArray()));
        return id;
    }

    void loadClass(long classObjId, String name) {
        long nameId = stringId(name);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(body);
        try {
            out.writeInt(nextClassSerial++);
            out.writeLong(classObjId);
            out.writeInt(0);
            out.writeLong(nameId);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        records.add(record(0x02, body.toByteArray()));
    }

    void startThread(int serial, long threadObjId, String name, String group) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(body);
        try {
            out.writeInt(serial);
            out.writeLong(threadObjId);
            out.writeInt(0);
            out.writeLong(stringId(name));
            out.writeLong(stringId(group));
            out.writeLong(0);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        records.add(record(0x0A, body.toByteArray()));
    }

    /** Instance field descriptor: field name and HPROF basic type code. */
    record Field(String name, int type) {
    }

    /** Static field descriptor and value: field name, HPROF basic type code, and value. */
    record Static(String name, int type, Object value) {
    }

    /** Instance field value: HPROF basic type code and value (object ID for {@link #TYPE_OBJECT}). */
    record Value(int type, Object value) {
    }

    void classDump(long classObjId, long superObjId, long loaderObjId,
                   List<Field> fields, List<Static> statics) {
        try {
            heapOut.writeByte(0x20);
            heapOut.writeLong(classObjId);
            heapOut.writeInt(0);
            heapOut.writeLong(superObjId);
            heapOut.writeLong(loaderObjId);
            heapOut.writeLong(0);   // signers
            heapOut.writeLong(0);   // protection domain
            heapOut.writeLong(0);   // reserved
            heapOut.writeLong(0);   // reserved
            // HPROF's instanceSize sums field widths using 8-byte object IDs without object header
            // or alignment padding; the importer computes true shallow size rather than trusting this field.
            int size = 0;
            for (Field f : fields) {
                size += valueSize(f.type());
            }
            heapOut.writeInt(size);
            heapOut.writeShort(0);  // constant pool entry count
            heapOut.writeShort(statics.size());
            for (Static s : statics) {
                heapOut.writeLong(stringId(s.name()));
                heapOut.writeByte(s.type());
                writeValue(s.type(), s.value());
            }
            heapOut.writeShort(fields.size());
            for (Field f : fields) {
                heapOut.writeLong(stringId(f.name()));
                heapOut.writeByte(f.type());
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** Field values ordered from the most-derived class up to {@code Object}, matching HPROF layout. */
    void instanceDump(long objId, long classObjId, List<Value> values) {
        try {
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(payload);
            for (Value v : values) {
                writeValueTo(out, v.type(), v.value());
            }
            heapOut.writeByte(0x21);
            heapOut.writeLong(objId);
            heapOut.writeInt(0);
            heapOut.writeLong(classObjId);
            heapOut.writeInt(payload.size());
            heapOut.write(payload.toByteArray());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    void objectArrayDump(long objId, long arrayClassObjId, long[] elements) {
        try {
            heapOut.writeByte(0x22);
            heapOut.writeLong(objId);
            heapOut.writeInt(0);
            heapOut.writeInt(elements.length);
            heapOut.writeLong(arrayClassObjId);
            for (long e : elements) {
                heapOut.writeLong(e);
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    void primitiveArrayDump(long objId, int elementType, int length) {
        try {
            heapOut.writeByte(0x23);
            heapOut.writeLong(objId);
            heapOut.writeInt(0);
            heapOut.writeInt(length);
            heapOut.writeByte(elementType);
            heapOut.write(new byte[length * valueSize(elementType)]);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** JNI global root sub-records carry a trailing JNI global ref ID that the parser must consume. */
    void rootJniGlobal(long objId) {
        try {
            heapOut.writeByte(0x01);
            heapOut.writeLong(objId);
            heapOut.writeLong(objId ^ 0x5A5A5A5AL);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    void root(int subTag, long objId, Integer threadSerial, Integer frame) {
        try {
            heapOut.writeByte(subTag);
            heapOut.writeLong(objId);
            if (threadSerial != null) {
                heapOut.writeInt(threadSerial);
            }
            if (frame != null) {
                heapOut.writeInt(frame);
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    Path write(Path path) throws IOException {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(file);
        out.write("JAVA PROFILE 1.0.2".getBytes(StandardCharsets.US_ASCII));
        out.writeByte(0);
        out.writeInt(8);
        out.writeLong(System.currentTimeMillis());
        for (byte[] r : records) {
            out.write(r);
        }
        out.write(record(0x1C, heap.toByteArray()));
        out.write(record(0x2C, new byte[0]));
        Files.write(path, file.toByteArray());
        return path;
    }

    private static byte[] record(int tag, byte[] body) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(buf);
        try {
            out.writeByte(tag);
            out.writeInt(0);
            out.writeInt(body.length);
            out.write(body);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return buf.toByteArray();
    }

    private void writeValue(int type, Object value) throws IOException {
        writeValueTo(heapOut, type, value);
    }

    private static void writeValueTo(DataOutputStream out, int type, Object value)
            throws IOException {
        switch (type) {
            case TYPE_OBJECT: out.writeLong(((Number) value).longValue()); break;
            case TYPE_INT: out.writeInt(((Number) value).intValue()); break;
            case TYPE_BYTE: out.writeByte(((Number) value).intValue()); break;
            default: throw new IllegalArgumentException("Unsupported HPROF value type in test builder: " + type);
        }
    }

    private static int valueSize(int type) {
        switch (type) {
            case TYPE_OBJECT: return 8;
            case TYPE_INT: return 4;
            case TYPE_BYTE: return 1;
            default: throw new IllegalArgumentException("Unsupported HPROF value type in test builder: " + type);
        }
    }
}
