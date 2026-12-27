package io.vlinx.profiler.engine.store;

/**
 * Access-pattern hint guiding {@link PageCache} placement and eviction for disk-backed vectors.
 *
 * <p>Has no effect on in-heap vectors and never alters computed results; an inaccurate hint affects
 * only cache hit rate.
 */
public enum AccessHint {

    /**
     * Random-access workload. Loaded pages enter at the MRU head so hot pages remain resident and
     * avoid disk reads.
     */
    RANDOM,

    /**
     * Sequential scan workload where each page is touched briefly once. Loaded pages are inserted
     * near the LRU tail so multi-hundred-megabyte linear scans do not evict hot random-access pages
     * (preventing scan pollution).
     */
    SEQUENTIAL
}
