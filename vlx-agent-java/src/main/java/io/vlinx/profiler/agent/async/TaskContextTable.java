package io.vlinx.profiler.agent.async;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/**
 * Bounded weak-identity map associating task instances with their captured
 * {@link AsyncContext.Snapshot}.
 *
 * <p>Used by {@link AsyncMode#TASK} (constructor capture) and {@code TimerTask} call-site
 * capture. Keys use weak references and reference identity ({@code ==}) rather than
 * {@code equals()} so application task objects are never retained past GC and distinct task
 * instances that compare equal do not collide across requests.
 */
final class TaskContextTable {

    /** Maximum concurrent entries before new captures are dropped and counted as overflow. */
    private static final int MAX_ENTRIES = 200_000;

    private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
    private final Map<Key, AsyncContext.Snapshot> entries = new HashMap<>();
    private long overflowCount;

    synchronized void put(Object task, AsyncContext.Snapshot snapshot) {
        purge();
        if (task == null || snapshot == null) {
            return;
        }
        if (entries.size() >= MAX_ENTRIES) {
            overflowCount++;
            return;
        }
        entries.put(new Key(task, collected), snapshot);
    }

    synchronized AsyncContext.Snapshot get(Object task) {
        if (task == null) {
            return null;
        }
        Key probe = LOOKUP_KEY.get();
        probe.aim(task);
        AsyncContext.Snapshot found = entries.get(probe);
        probe.aim(null);
        return found;
    }

    synchronized long overflowCount() {
        return overflowCount;
    }

    synchronized int size() {
        purge();
        return entries.size();
    }

    synchronized void reset() {
        entries.clear();
        overflowCount = 0;
        while (collected.poll() != null) {
            // Drain reference queue
        }
    }

    private void purge() {
        Reference<?> stale;
        while ((stale = collected.poll()) != null) {
            entries.remove(stale);
        }
    }

    private static final ThreadLocal<Key> LOOKUP_KEY =
            ThreadLocal.withInitial(() -> new Key(null, null));

    /** Weak identity key with cached identity hash code for post-GC queue eviction. */
    private static final class Key extends WeakReference<Object> {
        private int hash;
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
            return mine != null && mine == ((Key) other).get();
        }
    }
}
