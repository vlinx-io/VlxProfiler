package io.vlinx.profiler.agent.probe;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/**
 * Tracks in-flight asynchronous probe requests across threads from dispatch until completion.
 *
 * <p>Unlike synchronous calls where entry and exit happen on the same thread stack, asynchronous
 * requests (e.g. Cassandra {@code executeAsync()} returning a {@code CompletionStage}, or JAX-WS
 * {@code Response}) are dispatched on thread A and completed on thread B. This table correlates
 * the two endpoints using the application's correlation object as a weak identity key:
 * {@link #put} records the start state on dispatch, and {@link #take} removes and returns it upon
 * completion.
 *
 * <h2>Design Rules (Shared with {@link WeakIdentityTable})</h2>
 *
 * <ul>
 *   <li><b>Weak keys</b>: Correlation objects belong to the target application and must never be
 *       strongly retained by the profiler.</li>
 *   <li><b>Reference identity ({@code ==})</b>: Keys are compared by identity rather than
 *       {@code equals} to avoid invoking application methods or colliding across value-equal
 *       futures.</li>
 *   <li><b>Bounded capacity</b>: Capped at {@link #MAX_ENTRIES} with an explicit overflow counter
 *       so stalled or timed-out requests cannot grow unboundedly.</li>
 * </ul>
 *
 * <p>Intrinsic synchronization is sufficient here because entries correspond to millisecond-scale
 * network round-trips rather than sub-microsecond hot-path events.
 */
final class AsyncPendingTable {

    /**
     * Maximum number of concurrent in-flight async requests tracked before counting overflows.
     */
    private static final int MAX_ENTRIES = 20_000;

    private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
    private final Map<Key, Pending> pending = new HashMap<>();

    /** Number of async requests dropped because {@link #MAX_ENTRIES} was reached. */
    private long overflowCount;

    /** Primitive-only start record for an in-flight async request, retaining no application references. */
    static final class Pending {
        final int probeId;
        final int eventType;
        final int payloadIdx;
        final int splitIdx;
        final long startNanos;

        Pending(int probeId, int eventType, int payloadIdx, int splitIdx, long startNanos) {
            this.probeId = probeId;
            this.eventType = eventType;
            this.payloadIdx = payloadIdx;
            this.splitIdx = splitIdx;
            this.startNanos = startNanos;
        }
    }

    /** Records an in-flight entry if {@code key} and {@code record} are non-null and capacity permits. */
    synchronized void put(Object key, Pending record) {
        purge();
        if (key == null || record == null) {
            return;
        }
        if (pending.size() >= MAX_ENTRIES) {
            overflowCount++;
            return;
        }
        pending.put(new Key(key, collected), record);
    }

    /**
     * Removes and returns the pending record for {@code key}, or {@code null} if not present.
     */
    synchronized Pending take(Object key) {
        purge();
        if (key == null) {
            return null;
        }
        return pending.remove(new Key(key, null));
    }

    synchronized long overflowCount() {
        return overflowCount;
    }

    /** Returns the number of currently tracked in-flight entries after purging collected keys. */
    synchronized int size() {
        purge();
        return pending.size();
    }

    synchronized void reset() {
        pending.clear();
        overflowCount = 0;
        while (collected.poll() != null) {
            // Drain remaining enqueued references.
        }
    }

    /** Evicts entries whose correlation keys have already been garbage-collected. */
    private void purge() {
        Reference<?> stale;
        while ((stale = collected.poll()) != null) {
            pending.remove(stale);
        }
    }

    /** Weak reference key using identity hash code and reference equality. */
    private static final class Key extends WeakReference<Object> {
        private final int hash;

        Key(Object referent, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.hash = System.identityHashCode(referent);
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
            return mine != null && mine == ((Key) other).get();
        }
    }
}
