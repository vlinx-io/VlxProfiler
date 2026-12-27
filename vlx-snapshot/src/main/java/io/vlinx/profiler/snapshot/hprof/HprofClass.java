package io.vlinx.profiler.snapshot.hprof;

/**
 * Class definition parsed from an HPROF {@code CLASS_DUMP} sub-record.
 *
 * <p>Represents both class metadata (superclass, instance field layout, static fields) and a live
 * heap object (an instance of {@code java.lang.Class}). Both roles are required during import:
 * metadata decodes instance field payloads, while the class object itself is emitted into the heap
 * object table with outgoing edges for its static reference fields.
 */
final class HprofClass {

    /** Sentinel indicating this class is not a subclass of {@code java.lang.ref.Reference}. */
    static final int NOT_REFERENCE = -1;

    final long classObjId;
    final long superClassObjId;
    final long loaderObjId;
    final long signersObjId;
    final long protectionDomainObjId;
    final int instanceSize;

    /** Instance fields declared directly on this class (excluding superclasses). */
    final long[] fieldNameIds;
    final int[] fieldTypes;

    /** Class name normalized to JVM internal slash-separated form. */
    String name = "";

    HprofClass superClass;

    /** Index in the snapshot {@code ClassTable}, assigned when building the class table. */
    int vlxClassId = -1;

    /** Index of this {@code java.lang.Class} object in the snapshot heap object table. */
    int objectIndex = -1;

    /**
     * Reference strength applied to {@code referent} edges of instances of this class
     * (see {@code VlxFormat.REF_STRENGTH_*}), or {@link #NOT_REFERENCE} for ordinary classes.
     */
    int referentStrength = NOT_REFERENCE;

    /** Flattened field types from this class up to {@code Object}, matching HPROF instance byte order. */
    int[] layoutTypes;
    /** Snapshot string pool index for each field in {@link #layoutTypes}. */
    int[] layoutNameStrIdx;
    /** True at the slot corresponding to {@code java.lang.ref.Reference.referent}. */
    boolean[] layoutReferent;
    /** Total serialized payload bytes per instance in the HPROF stream, computed from layout. */
    int layoutBytes;

    /** Total bytes occupied by primitive fields across the inheritance chain. */
    int layoutPrimBytes;
    /** Total number of object reference fields across the inheritance chain. */
    int layoutOopCount;

    /**
     * Estimated shallow size of an instance on the JVM heap.
     *
     * <p>{@link #instanceSize} from HPROF cannot be used directly because HPROF sums raw field
     * sizes assuming 8-byte object IDs and omits both the object header and 8-byte alignment
     * padding (e.g. {@code java.lang.String} is 14 in HPROF vs. 24 bytes on heap).
     */
    long instanceShallow;

    HprofClass(long classObjId, long superClassObjId, long loaderObjId, long signersObjId,
               long protectionDomainObjId, int instanceSize,
               long[] fieldNameIds, int[] fieldTypes) {
        this.classObjId = classObjId;
        this.superClassObjId = superClassObjId;
        this.loaderObjId = loaderObjId;
        this.signersObjId = signersObjId;
        this.protectionDomainObjId = protectionDomainObjId;
        this.instanceSize = instanceSize;
        this.fieldNameIds = fieldNameIds;
        this.fieldTypes = fieldTypes;
    }
}
