package io.vlinx.profiler.agent.probe;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/**
 * Associates an application object with a numeric ID so it can later be looked up by reference.
 *
 * <p>Used wherever <b>metadata is captured at point A and needed later at point B</b>:
 *
 * <ul>
 *   <li>Control Objects: native assigns an ID when a connection opens, while {@code close()}
 *       receives only the connection instance and must resolve that ID.</li>
 *   <li>Prepared Statements: SQL text is only available at {@code prepareStatement(sql)},
 *       whereas no-arg {@code execute()} must look up the SQL from the statement object.</li>
 * </ul>
 *
 * <h2>Core invariants</h2>
 *
 * <p><b>Never pin application objects.</b> Storing target objects as strong {@code HashMap} keys
 * would prevent leaked connections from ever being garbage-collected, turning leak detection
 * into an actual memory leak. Keys are wrapped in {@link WeakReference} and stale map shells
 * are drained via a {@link ReferenceQueue}.
 *
 * <p><b>Compare by reference identity ({@code ==}), never {@code equals}.</b> Connection pools
 * frequently hand out wrapper objects whose {@code equals} delegates to the underlying physical
 * connection; comparing by {@code equals} would cause closing one wrapper to unregister another.
 *
 * <h2>Synchronization trade-off</h2>
 *
 * <p>Lock-free discipline applies to the high-frequency event recording path (hundreds of
 * thousands of events per second). Opening or closing connections and preparing statements are
 * millisecond-scale operations involving network handshakes or statement parsing, where an
 * uncontended monitor lock adds negligible overhead compared to the complexity of a custom
 * lock-free weak identity map.
 */
final class WeakIdentityTable {

    /** Maximum number of tracked entries to bound memory under sustained leaks. */
    private static final int MAX_ENTRIES = 200_000;

    private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
    private final Map<Key, Long> ids = new HashMap<>();

    /** Number of insertions dropped after hitting {@link #MAX_ENTRIES}. */
    private long overflowCount;

    /**
     * Associates {@code object} with {@code id}.
     *
     * @param id positive numeric identifier; {@code <= 0} is ignored
     */
    synchronized void put(Object object, long id) {
        purge();
        if (object == null || id <= 0) {
            return;
        }
        if (ids.size() >= MAX_ENTRIES) {
            overflowCount++;
            return;
        }
        ids.put(new Key(object, collected), id);
    }

    /**
     * Looks up the ID associated with {@code object} without removing it.
     *
     * @return associated ID, or {@code 0} if not registered
     */
    synchronized long get(Object object) {
        if (object == null) {
            return 0;
        }
        // Reuse a thread-local probe key to avoid allocating on lookup; it never enters the map.
        Key probe = LOOKUP_KEY.get();
        probe.aim(object);
        Long id = ids.get(probe);
        probe.aim(null);
        return id == null ? 0 : id;
    }

    private static final ThreadLocal<Key> LOOKUP_KEY =
            ThreadLocal.withInitial(() -> new Key(null, null));

    /**
     * Removes and returns the ID associated with {@code object}.
     *
     * @return associated ID, or {@code 0} if not registered
     */
    synchronized long remove(Object object) {
        purge();
        if (object == null) {
            return 0;
        }
        Long id = ids.remove(new Key(object, null));
        return id == null ? 0 : id;
    }

    synchronized long overflowCount() {
        return overflowCount;
    }

    synchronized int size() {
        purge();
        return ids.size();
    }

    synchronized void reset() {
        ids.clear();
        overflowCount = 0;
        while (collected.poll() != null) {
            // Drain any remaining enqueued references.
        }
    }

    /**
     * Evicts map entries whose referents have been garbage-collected.
     *
     * <p>Native-side open control-object records intentionally remain active when unclosed
     * connections are garbage-collected, while the Java-side lookup shells can be reclaimed.
     */
    private void purge() {
        Reference<?> stale;
        while ((stale = collected.poll()) != null) {
            ids.remove(stale);
        }
    }

    /**
     * Weak map key compared by reference identity.
     *
     * <p>{@code hashCode} caches {@link System#identityHashCode} permanently so that collected
     * entries (whose referent is {@code null}) can still be located and removed by {@link #purge()}.
     */
    private static final class Key extends WeakReference<Object> {
        private int hash;
        /** Used only by the per-thread lookup probe key, which never enters the map. */
        private Object aimed;

        Key(Object referent, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.hash = System.identityHashCode(referent);
        }

        void aim(Object target) {
            this.aimed = target;
            this.hash = System.identityHashCode(target);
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
            // Two cleared keys cannot be distinguished by referent; leave removal to purge() by Key identity.
            return mine != null && mine == ((Key) other).get();
        }
    }
}
