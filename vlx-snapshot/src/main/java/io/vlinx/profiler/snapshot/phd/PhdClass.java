package io.vlinx.profiler.snapshot.phd;

/**
 * Class definition parsed from a PHD {@code TAG_CLASS} record.
 *
 * <p>Represents both class metadata (name, superclass, instance shallow size) and the
 * {@code java.lang.Class} heap object itself, whose outgoing references represent static reference
 * fields.
 *
 * <p>Compared to HPROF, PHD omits two pieces of metadata: <b>field layouts/names</b> (PHD records
 * only unlabeled reference target deltas) and <b>class loaders</b> (so identically named classes
 * loaded by distinct class loaders merge into one {@code ClassTable} entry).
 */
final class PhdClass {

    /** Heap address of this {@code java.lang.Class} object. */
    final long classObjAddress;
    /** Heap address of the superclass object, or 0 if none ({@code java/lang/Object}, interfaces, primitives). */
    final long superAddress;
    /** Actual instance shallow size in bytes recorded by OpenJ9 (including header and alignment). */
    final int instanceSize;
    /** Class name normalized to JVM internal slash-separated form. */
    final String name;

    /** Index in the snapshot {@code ClassTable}, assigned when building the class table. */
    int vlxClassId = -1;

    PhdClass(long classObjAddress, long superAddress, int instanceSize, String name) {
        this.classObjAddress = classObjAddress;
        this.superAddress = superAddress;
        this.instanceSize = instanceSize;
        this.name = name;
    }
}
