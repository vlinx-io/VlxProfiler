package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;

/**
 * GC root table. Reachability analysis, the Dominator Tree, and paths to GC roots in the
 * Heap Walker all start from these entries.
 */
public final class HeapRoots {

    private final int[] objectId;
    private final int[] rootType;
    private final int[] threadId;
    private final int[] stackId;

    public HeapRoots(int[] objectId, int[] rootType, int[] threadId, int[] stackId) {
        this.objectId = objectId;
        this.rootType = rootType;
        this.threadId = threadId;
        this.stackId = stackId;
    }

    public static HeapRoots empty() {
        return new HeapRoots(new int[0], new int[0], new int[0], new int[0]);
    }

    public int count() {
        return objectId.length;
    }

    public int objectIdAt(int i) {
        return objectId[i];
    }

    public int rootTypeAt(int i) {
        return rootType[i];
    }

    public String rootTypeNameAt(int i) {
        return VlxFormat.rootTypeName(rootType[i]);
    }

    /** Associated thread ID, or -1 for roots not tied to a thread. */
    public int threadIdAt(int i) {
        return threadId[i];
    }

    /** Associated stack trace ID, or -1 when no stack trace is recorded. */
    public int stackIdAt(int i) {
        return stackId[i];
    }

    /** Returns a copy of all root object IDs (may contain duplicates if an object is rooted multiple ways). */
    public int[] objectIds() {
        return objectId.clone();
    }
}
