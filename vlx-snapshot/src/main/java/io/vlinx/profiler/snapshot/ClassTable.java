package io.vlinx.profiler.snapshot;

/**
 * Class dictionary table. A class ID is its index in this table, referenced by heap objects
 * and allocation samples.
 *
 * <p>Stored as columnar primitive arrays for the same allocation and cache-locality reasons as
 * {@link MethodTable}.
 */
public final class ClassTable {

    /** Bit 0: array class. */
    public static final int FLAG_ARRAY = 1;
    /** Bit 1: interface. */
    public static final int FLAG_INTERFACE = 1 << 1;
    /** Bit 2: primitive array class (such as {@code int[]}). */
    public static final int FLAG_PRIMITIVE_ARRAY = 1 << 2;

    private final StringPool strings;
    private final int[] nameIdx;
    private final int[] loaderIdx;
    private final long[] instanceSize;
    private final int[] superClassId;
    private final int[] flags;

    public ClassTable(StringPool strings, int[] nameIdx, int[] loaderIdx,
                      long[] instanceSize, int[] superClassId, int[] flags) {
        this.strings = strings;
        this.nameIdx = nameIdx;
        this.loaderIdx = loaderIdx;
        this.instanceSize = instanceSize;
        this.superClassId = superClassId;
        this.flags = flags;
    }

    public static ClassTable empty(StringPool strings) {
        return new ClassTable(strings, new int[0], new int[0], new long[0], new int[0], new int[0]);
    }

    public int size() {
        return nameIdx.length;
    }

    /** JVM internal class name, such as {@code java/lang/String}. */
    public String name(int classId) {
        return strings.get(nameIdx[classId]);
    }

    /** Dotted display class name, such as {@code java.lang.String}. */
    public String displayName(int classId) {
        return name(classId).replace('/', '.');
    }

    public int nameIndex(int classId) {
        return nameIdx[classId];
    }

    /** Class loader description string; empty string denotes the bootstrap class loader. */
    public String classLoader(int classId) {
        return strings.get(loaderIdx[classId]);
    }

    /** Shallow size of an instance; 0 for array classes whose per-instance size lives on the object record. */
    public long instanceSize(int classId) {
        return instanceSize[classId];
    }

    /** Superclass ID, or -1 if none ({@code Object}, interfaces, primitive arrays). */
    public int superClassId(int classId) {
        return superClassId[classId];
    }

    public int flags(int classId) {
        return flags[classId];
    }

    public boolean isArray(int classId) {
        return (flags[classId] & FLAG_ARRAY) != 0;
    }

    public boolean isInterface(int classId) {
        return (flags[classId] & FLAG_INTERFACE) != 0;
    }

    /** Finds a class ID by JVM internal name via linear scan (-1 if absent); intended for one-off lookups. */
    public int findByName(String jvmName) {
        for (int i = 0; i < nameIdx.length; i++) {
            if (name(i).equals(jvmName)) {
                return i;
            }
        }
        return -1;
    }
}
