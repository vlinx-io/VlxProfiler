package io.vlinx.profiler.agent.probe;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/**
 * Tracks active in-flight streaming calls from dispatch until completion.
 *
 * <p>A streaming call dispatches a single request, receives zero or more incremental chunks, and
 * finishes with a terminal close or error signal. Entries are registered on {@link #open}, updated
 * on each chunk via {@link #noteItem}, and removed on {@link #close}. Keys are the per-stream
 * correlation objects owned by the target library (e.g. a LangChain4j streaming response listener).
 *
 * <p>Kept separate from {@link AsyncPendingTable} because async pending entries are write-once,
 * whereas stream records mutate in place as chunks arrive (item count and first-item timestamp).
 *
 * <h2>Invariants shared with {@link WeakIdentityTable}</h2>
 *
 * <p><b>Weak keys.</b> Correlation keys belong to the application; strong references would leak
 * abandoned streams.
 *
 * <p><b>Identity equality.</b> Keys are matched by {@code ==} rather than {@code equals()}.
 *
 * <p><b>Bounded capacity with explicit overflow accounting.</b> Prevents unbounded growth if an
 * application opens streams without ever closing them.
 *
 * <h2>Synchronization</h2>
 *
 * <p>Chunk callbacks arrive at tens to hundreds of items per second per stream -- orders of
 * magnitude below the hundreds of thousands of synchronous probe events per second -- so intrinsic
 * locking on this table adds negligible overhead.
 */
final class StreamTable {

    /**
     * Maximum concurrent in-flight streams tracked before counting overflows (matches
     * {@link AsyncPendingTable}).
     */
    private static final int MAX_ENTRIES = 20_000;

    private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
    private final Map<Key, Open> open = new HashMap<>();

    /** Number of streams rejected because the table reached {@link #MAX_ENTRIES}. */
    private long overflowCount;

    /**
     * State for one in-flight stream.
     *
     * <p>Holds only primitive fields so no application objects are retained. Mutable fields are
     * guarded by the enclosing {@link StreamTable} monitor.
     */
    static final class Open {
        final int probeId;
        final int eventType;
        final int payloadIdx;
        final int splitIdx;
        final long startNanos;
        /** Number of chunks received so far. */
        int items;
        /** Timestamp when the first chunk arrived, or {@code 0} if no chunks have arrived yet. */
        long firstItemNanos;

        Open(int probeId, int eventType, int payloadIdx, int splitIdx, long startNanos) {
            this.probeId = probeId;
            this.eventType = eventType;
            this.payloadIdx = payloadIdx;
            this.splitIdx = splitIdx;
            this.startNanos = startNanos;
        }
    }

    /**
     * Registers an in-flight stream.
     *
     * @return {@code true} if registered; {@code false} if {@code key} or {@code record} is
     *         {@code null}, {@code key} is already registered, or capacity was exceeded
     */
    synchronized boolean open(Object key, Open record) {
        purge();
        if (key == null || record == null) {
            return false;
        }
        Key wrapped = new Key(key, collected);
        if (open.containsKey(wrapped)) {
            // Same listener intercepted at two client layers; ignore the duplicate inner bind
            return false;
        }
        if (open.size() >= MAX_ENTRIES) {
            overflowCount++;
            return false;
        }
        open.put(wrapped, record);
        return true;
    }

    /**
     * Records arrival of one stream chunk.
     *
     * @param now arrival timestamp in nanoseconds
     * @return {@code true} if {@code key} matched an active stream, {@code false} otherwise
     */
    synchronized boolean noteItem(Object key, long now) {
        if (key == null) {
            return false;
        }
        Open record = open.get(new Key(key, null));
        if (record == null) {
            return false;
        }
        record.items++;
        if (record.firstItemNanos == 0) {
            record.firstItemNanos = now;
        }
        return true;
    }

    /**
     * Removes and returns the active stream record for {@code key}, or {@code null} if not found.
     */
    synchronized Open close(Object key) {
        purge();
        if (key == null) {
            return null;
        }
        return open.remove(new Key(key, null));
    }

    synchronized long overflowCount() {
        return overflowCount;
    }

    /** Returns the number of currently open streams after purging garbage-collected keys. */
    synchronized int size() {
        purge();
        return open.size();
    }

    synchronized void reset() {
        open.clear();
        overflowCount = 0;
        while (collected.poll() != null) {
            // Drain remaining references from the queue
        }
    }

    /** Evicts entries whose weak correlation keys have been garbage-collected. */
    private void purge() {
        Reference<?> stale;
        while ((stale = collected.poll()) != null) {
            open.remove(stale);
        }
    }

    /** Weak identity key; mirrors {@link AsyncPendingTable}. */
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
