package io.vlinx.profiler.server.live;

import io.vlinx.profiler.protocol.FrameCodec;

import java.util.ArrayList;
import java.util.List;

/**
 * Incremental lookup tables streamed from the agent: methods, classes, threads, stack nodes, and probes.
 *
 * <p>Event frames carry integer indices while full names are sent once in dictionary frames so
 * high-frequency sample streams do not repeat symbol strings.
 *
 * <p><b>Append-only by design.</b> Ring buffers evict old events, but dictionary entries must
 * remain retained because surviving events still reference them. Even in a day-long session, a few
 * tens of thousands of method entries occupy only a few megabytes.
 *
 * <p>Call stacks are stored as a prefix <b>tree</b> matching the snapshot {@code STACKS} section:
 * each stack ID identifies a node whose path to the root forms the full call stack, deduplicating
 * shared framework prefixes.
 */
public final class LiveDictionary {

    /** Dictionary entry kinds carried in {@code FRAME_DICTIONARY}. */
    public static final int KIND_METHOD = 1;
    public static final int KIND_CLASS = 2;
    public static final int KIND_THREAD = 3;
    public static final int KIND_STACK_NODE = 4;
    /**
     * Probe descriptor: internal name, display name, and whether it acts as a split context.
     *
     * <p>Probes are registered during Java-side agent initialization after the initial handshake,
     * so they are streamed incrementally as dictionary entries.
     */
    public static final int KIND_PROBE = 5;

    /** Method descriptor entry. */
    public static final class Method {
        public final String className;
        public final String methodName;
        public final String signature;
        public final String sourceFile;
        public final int lineNumber;

        Method(String className, String methodName, String signature,
               String sourceFile, int lineNumber) {
            this.className = className;
            this.methodName = methodName;
            this.signature = signature;
            this.sourceFile = sourceFile;
            this.lineNumber = lineNumber;
        }
    }

    /** Class descriptor entry. */
    public static final class ClassInfo {
        public final String name;
        public final String classLoader;
        public final long instanceSize;
        /** Superclass index, or -1 if none. */
        public final int superClassId;
        /** Bit 0: array class; bit 1: interface; bit 2: primitive array. */
        public final int flags;

        ClassInfo(String name, String classLoader, long instanceSize,
                  int superClassId, int flags) {
            this.name = name;
            this.classLoader = classLoader;
            this.instanceSize = instanceSize;
            this.superClassId = superClassId;
            this.flags = flags;
        }
    }

    /** Thread descriptor entry. */
    public static final class ThreadInfo {
        public final String name;
        public final String group;
        public final long osThreadId;
        public final long startTimeNanos;
        public final int flags;

        ThreadInfo(String name, String group, long osThreadId, long startTimeNanos, int flags) {
            this.name = name;
            this.group = group;
            this.osThreadId = osThreadId;
            this.startTimeNanos = startTimeNanos;
            this.flags = flags;
        }
    }

    /** Probe descriptor entry. */
    public static final class ProbeInfo {
        public final String name;
        public final String displayName;
        /** Split probes establish a call context under which nested events are grouped. */
        public final boolean split;

        ProbeInfo(String name, String displayName, boolean split) {
            this.name = name;
            this.displayName = displayName;
            this.split = split;
        }
    }

    /**
     * A node in the call-stack prefix tree.
     *
     * <p>{@code parent} is the parent node index, or -1 for a root frame at the bottom of the stack.
     */
    public static final class StackNode {
        public final int parent;
        public final int methodId;
        public final int lineNumber;
        public final int bci;

        StackNode(int parent, int methodId, int lineNumber, int bci) {
            this.parent = parent;
            this.methodId = methodId;
            this.lineNumber = lineNumber;
            this.bci = bci;
        }
    }

    private final List<Method> methods = new ArrayList<>();
    private final List<ClassInfo> classes = new ArrayList<>();
    private final List<ThreadInfo> threads = new ArrayList<>();
    private final List<StackNode> stackNodes = new ArrayList<>();
    private final List<ProbeInfo> probes = new ArrayList<>();

    /**
     * Accepts a dictionary batch frame.
     *
     * <p>Each frame carries its <b>starting index</b> so retransmitted batches (for example after
     * a reconnect) are detected and ignored rather than appended twice, which would shift all
     * subsequent indices.
     */
    public synchronized void accept(byte[] payload) {
        FrameCodec.Cursor c = new FrameCodec.Cursor(payload);
        int kind = c.varintAsInt();
        int firstIndex = c.varintAsInt();
        int count = c.varintAsInt();
        List<?> target = listOf(kind);
        if (target == null) {
            return;     // Unknown dictionary kind from a newer agent; skip safely.
        }
        if (firstIndex != target.size()) {
            // A lower start index indicates a duplicate retransmission; a gap indicates lost entries.
            if (firstIndex < target.size()) {
                return;
            }
            throw new IllegalStateException("Dictionary frame index mismatch: batch starts at " + firstIndex
                    + ", current size is " + target.size() + ", missing "
                    + (firstIndex - target.size()) + " entries");
        }
        for (int i = 0; i < count; i++) {
            switch (kind) {
                case KIND_METHOD:
                    methods.add(new Method(c.text(), c.text(), c.text(), c.text(), c.varintAsInt()));
                    break;
                case KIND_CLASS:
                    // Superclass ID is encoded + 1; 0 means no superclass.
                    classes.add(new ClassInfo(c.text(), c.text(), c.varint(),
                            c.varintAsInt() - 1, c.varintAsInt()));
                    break;
                case KIND_THREAD:
                    // OS thread ID is encoded + 1; 0 means unavailable (virtual or pre-existing thread).
                    threads.add(new ThreadInfo(c.text(), c.text(), c.varint() - 1,
                            c.varint(), c.varintAsInt()));
                    break;
                case KIND_STACK_NODE:
                    // Parent node ID and line number are encoded + 1; 0 means none/unknown.
                    stackNodes.add(new StackNode(c.varintAsInt() - 1, c.varintAsInt(),
                            c.varintAsInt() - 1, c.varintAsInt()));
                    break;
                case KIND_PROBE:
                    probes.add(new ProbeInfo(c.text(), c.text(), c.bool()));
                    break;
                default:
                    return;
            }
        }
    }

    /** Encodes a method dictionary batch, shared between tests and the Java-side agent codec. */
    public static byte[] encodeMethods(int firstIndex, List<Method> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(KIND_METHOD).varint(firstIndex).varint(batch.size());
        for (Method m : batch) {
            b.text(m.className).text(m.methodName).text(m.signature)
                    .text(m.sourceFile).varint(m.lineNumber);
        }
        return b.toByteArray();
    }

    public static byte[] encodeThreads(int firstIndex, List<ThreadInfo> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(KIND_THREAD).varint(firstIndex).varint(batch.size());
        for (ThreadInfo t : batch) {
            b.text(t.name).text(t.group).varint(t.osThreadId + 1)
                    .varint(t.startTimeNanos).varint(t.flags);
        }
        return b.toByteArray();
    }

    public static byte[] encodeClasses(int firstIndex, List<ClassInfo> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(KIND_CLASS).varint(firstIndex).varint(batch.size());
        for (ClassInfo k : batch) {
            b.text(k.name).text(k.classLoader).varint(k.instanceSize)
                    .varint(k.superClassId + 1).varint(k.flags);
        }
        return b.toByteArray();
    }

    public static byte[] encodeProbes(int firstIndex, List<ProbeInfo> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(KIND_PROBE).varint(firstIndex).varint(batch.size());
        for (ProbeInfo p : batch) {
            b.text(p.name).text(p.displayName).bool(p.split);
        }
        return b.toByteArray();
    }

    public static ProbeInfo probe(String name, String displayName, boolean split) {
        return new ProbeInfo(name, displayName, split);
    }

    public static byte[] encodeStackNodes(int firstIndex, List<StackNode> batch) {
        FrameCodec.Builder b = new FrameCodec.Builder();
        b.varint(KIND_STACK_NODE).varint(firstIndex).varint(batch.size());
        for (StackNode n : batch) {
            b.varint(n.parent + 1).varint(n.methodId).varint(n.lineNumber + 1).varint(n.bci);
        }
        return b.toByteArray();
    }

    public static Method method(String className, String methodName, String signature,
                                String sourceFile, int lineNumber) {
        return new Method(className, methodName, signature, sourceFile, lineNumber);
    }

    public static ThreadInfo thread(String name, String group, long osThreadId,
                                    long startTimeNanos, int flags) {
        return new ThreadInfo(name, group, osThreadId, startTimeNanos, flags);
    }

    public static ClassInfo classInfo(String name, String classLoader, long instanceSize,
                                      int superClassId, int flags) {
        return new ClassInfo(name, classLoader, instanceSize, superClassId, flags);
    }

    public static StackNode stackNode(int parent, int methodId, int lineNumber, int bci) {
        return new StackNode(parent, methodId, lineNumber, bci);
    }

    private List<?> listOf(int kind) {
        switch (kind) {
            case KIND_METHOD: return methods;
            case KIND_CLASS: return classes;
            case KIND_THREAD: return threads;
            case KIND_STACK_NODE: return stackNodes;
            case KIND_PROBE: return probes;
            default: return null;
        }
    }

    public synchronized List<Method> methods() {
        return List.copyOf(methods);
    }

    public synchronized List<ClassInfo> classes() {
        return List.copyOf(classes);
    }

    public synchronized List<ThreadInfo> threads() {
        return List.copyOf(threads);
    }

    public synchronized List<StackNode> stackNodes() {
        return List.copyOf(stackNodes);
    }

    public synchronized int methodCount() {
        return methods.size();
    }

    public synchronized int stackNodeCount() {
        return stackNodes.size();
    }

    public synchronized int threadCount() {
        return threads.size();
    }

    public synchronized List<ProbeInfo> probes() {
        return List.copyOf(probes);
    }
}
