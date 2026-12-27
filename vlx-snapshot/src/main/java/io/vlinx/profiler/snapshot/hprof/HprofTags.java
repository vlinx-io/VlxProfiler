package io.vlinx.profiler.snapshot.hprof;

/**
 * Record tags, heap sub-record tags, and basic type codes in the binary HPROF format.
 *
 * <p>Binary HPROF is HotSpot's standard heap dump format emitted by {@code jmap -dump:format=b}
 * and {@code jcmd <pid> GC.heap_dump}. An HPROF file consists of a header followed by top-level
 * records of the form {@code [u1 tag][u4 timeMicros][u4 length][body]}. Heap objects live inside
 * {@link #TAG_HEAP_DUMP_SEGMENT} (or {@link #TAG_HEAP_DUMP}) payloads as packed sub-records.
 *
 * <p>Constants follow the HotSpot {@code hprof_b_spec.h} definition.
 */
final class HprofTags {

    private HprofTags() {
    }

    // ---- Top-level record tags ----

    /** UTF-8 string entry referenced by string ID from class and field records. */
    static final int TAG_STRING = 0x01;
    /** Loaded class entry: class serial number, class object ID, and class name string ID. */
    static final int TAG_LOAD_CLASS = 0x02;
    static final int TAG_UNLOAD_CLASS = 0x03;
    static final int TAG_STACK_FRAME = 0x04;
    static final int TAG_STACK_TRACE = 0x05;
    static final int TAG_ALLOC_SITES = 0x06;
    static final int TAG_HEAP_SUMMARY = 0x07;
    /** Thread start entry: thread serial number, thread object ID, and thread/group name string IDs. */
    static final int TAG_START_THREAD = 0x0A;
    static final int TAG_END_THREAD = 0x0B;
    /** Legacy single-record heap dump (same sub-record layout as {@link #TAG_HEAP_DUMP_SEGMENT}). */
    static final int TAG_HEAP_DUMP = 0x0C;
    static final int TAG_CPU_SAMPLES = 0x0D;
    static final int TAG_CONTROL_SETTINGS = 0x0E;
    /** Segmented heap dump chunk used when heap size exceeds a single 32-bit record length. */
    static final int TAG_HEAP_DUMP_SEGMENT = 0x1C;
    static final int TAG_HEAP_DUMP_END = 0x2C;

    // ---- Heap dump sub-record tags ----

    static final int HEAP_ROOT_UNKNOWN = 0xFF;
    static final int HEAP_ROOT_JNI_GLOBAL = 0x01;
    static final int HEAP_ROOT_JNI_LOCAL = 0x02;
    static final int HEAP_ROOT_JAVA_FRAME = 0x03;
    static final int HEAP_ROOT_NATIVE_STACK = 0x04;
    static final int HEAP_ROOT_STICKY_CLASS = 0x05;
    static final int HEAP_ROOT_THREAD_BLOCK = 0x06;
    static final int HEAP_ROOT_MONITOR_USED = 0x07;
    static final int HEAP_ROOT_THREAD_OBJ = 0x08;
    /** Class definition: superclass, class loader, static fields, and declared instance field layout. */
    static final int HEAP_CLASS_DUMP = 0x20;
    /** Object instance: class object ID and packed field values ordered by class hierarchy layout. */
    static final int HEAP_INSTANCE_DUMP = 0x21;
    /** Object array: array class ID and element object IDs. */
    static final int HEAP_OBJECT_ARRAY_DUMP = 0x22;
    /** Primitive array (e.g. {@code byte[]}): element type and raw element bytes without outgoing references. */
    static final int HEAP_PRIM_ARRAY_DUMP = 0x23;

    // ---- Basic type codes ----

    static final int TYPE_OBJECT = 2;
    static final int TYPE_BOOLEAN = 4;
    static final int TYPE_CHAR = 5;
    static final int TYPE_FLOAT = 6;
    static final int TYPE_DOUBLE = 7;
    static final int TYPE_BYTE = 8;
    static final int TYPE_SHORT = 9;
    static final int TYPE_INT = 10;
    static final int TYPE_LONG = 11;

    /** Serialized byte width of {@code type} inside an HPROF stream ({@code idSize} for object references). */
    static int valueSize(int type, int idSize) {
        switch (type) {
            case TYPE_OBJECT: return idSize;
            case TYPE_BOOLEAN:
            case TYPE_BYTE: return 1;
            case TYPE_CHAR:
            case TYPE_SHORT: return 2;
            case TYPE_FLOAT:
            case TYPE_INT: return 4;
            case TYPE_DOUBLE:
            case TYPE_LONG: return 8;
            default: return -1;
        }
    }

    /** JVM internal array class name for a primitive basic type (e.g. {@code [B}), or null if not primitive. */
    static String primitiveArrayClassName(int type) {
        switch (type) {
            case TYPE_BOOLEAN: return "[Z";
            case TYPE_CHAR: return "[C";
            case TYPE_FLOAT: return "[F";
            case TYPE_DOUBLE: return "[D";
            case TYPE_BYTE: return "[B";
            case TYPE_SHORT: return "[S";
            case TYPE_INT: return "[I";
            case TYPE_LONG: return "[J";
            default: return null;
        }
    }
}
