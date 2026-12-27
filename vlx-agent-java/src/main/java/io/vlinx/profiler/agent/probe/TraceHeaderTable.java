package io.vlinx.profiler.agent.probe;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/**
 * Temporarily associates an extracted {@code traceparent} header with an object instance
 * so it can be retrieved and removed later using that same object reference.
 *
 * <h2>Motivation</h2>
 *
 * <p>Required for gRPC server instrumentation. Inbound request headers ({@code Metadata})
 * appear only once as an argument to {@code ServerCallHandler.startCall(ServerCall, Metadata)},
 * whereas actual invocation of user application code -- where the server span should open --
 * occurs later in {@code UnaryServerCallListener.onHalfClose()}, when only the listener is in hand.
 *
 * <p><b>Passing via {@code ThreadLocal} is incorrect.</b> gRPC dispatches the callbacks of a
 * call through a serializing executor that guarantees ordering, not thread affinity. If the
 * thread changes, a thread-local lookup misses or, worse, picks up a stale header left behind
 * by an unrelated call -- silently cross-wiring two traces. Keying by object identity on the
 * per-call {@code ServerCall} instance avoids both failure modes.
 *
 * <h2>Shared invariants with {@link WeakIdentityTable}</h2>
 *
 * <p>First, keys are held via weak references so application objects are never pinned in memory.
 * Second, keys are compared by reference identity ({@code ==}) rather than {@code equals}.
 * Unlike {@link WeakIdentityTable}, which maps objects to primitive IDs (payload indices or
 * control object IDs), this table maps objects to header strings.
 *
 * <p>Entries are removed on first retrieval: each RPC consumes its header at most once, so
 * retaining entries would only cause unnecessary table growth.
 */
final class TraceHeaderTable {

    /**
     * Maximum number of live entries.
     *
     * <p>Under normal operation an entry lives for only the few milliseconds of an active RPC,
     * keeping table occupancy bounded by in-flight concurrency. This cap guards against gRPC
     * version changes where stored headers are never consumed; once full, new entries are
     * dropped and counted via {@link #overflows()}.
     */
    private static final int MAX_ENTRIES = 20_000;

    private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
    private final Map<Key, String> headers = new HashMap<>();

    /** Number of entries dropped because {@link #MAX_ENTRIES} was reached. */
    private long overflowCount;

    synchronized void put(Object key, String header) {
        purge();
        if (key == null || header == null) {
            return;
        }
        if (headers.size() >= MAX_ENTRIES) {
            overflowCount++;
            return;
        }
        headers.put(new Key(key, collected), header);
    }

    /** Retrieves and removes the header associated with {@code key}, or {@code null} if absent. */
    synchronized String take(Object key) {
        purge();
        if (key == null) {
            return null;
        }
        Key probe = LOOKUP_KEY.get();
        probe.aim(key);
        try {
            return headers.remove(probe);
        } finally {
            probe.aim(null);
        }
    }

    synchronized int size() {
        purge();
        return headers.size();
    }

    synchronized long overflows() {
        return overflowCount;
    }

    /** Evicts stale map entries whose weak key referents have been garbage-collected. */
    private void purge() {
        Reference<?> dead;
        while ((dead = collected.poll()) != null) {
            headers.remove(dead);
        }
    }

    /**
     * Per-thread reusable lookup key.
     *
     * <p>Allocating a new {@code WeakReference} per lookup would create extra garbage and
     * reference-queue traffic on every RPC, following the same pattern as {@link WeakIdentityTable}.
     */
    private static final ThreadLocal<Key> LOOKUP_KEY =
            ThreadLocal.withInitial(() -> new Key(null, null));

    /** Weak map key compared strictly by reference identity. */
    private static final class Key extends WeakReference<Object> {
        private int hash;
        /** Temporary target used during map lookups to avoid allocating a {@link WeakReference}. */
        private Object aimed;

        Key(Object referent, ReferenceQueue<Object> queue) {
            super(referent, queue);
            hash = referent == null ? 0 : System.identityHashCode(referent);
        }

        void aim(Object target) {
            aimed = target;
            hash = target == null ? 0 : System.identityHashCode(target);
        }

        @Override
        public Object get() {
            return aimed != null ? aimed : super.get();
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof Key)) {
                return false;
            }
            Object mine = get();
            Object theirs = ((Key) other).get();
            return mine != null && mine == theirs;
        }
    }
}
