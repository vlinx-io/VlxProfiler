package io.vlinx.profiler.engine.store;

/** Where work arrays are stored during heap analysis. */
public enum StorageMode {

    /** Automatically selects storage by object count: JVM heap for small heaps, disk for large heaps. See {@link WorkArrays#SPILL_THRESHOLD_PROPERTY}. */
    AUTO,

    /** Forces allocation on the JVM heap. Fast, with memory usage scaling linearly with object count. */
    HEAP,

    /** Forces disk-backed storage. Slower, but caps resident memory so hundreds of millions of objects will not trigger an OOM. */
    DISK
}
