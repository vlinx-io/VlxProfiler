package io.vlinx.profiler.agent.probe;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/** Bounded weak-key identity map; values must not strongly reference their key or its class loader. */
final class BoundedWeakIdentityMap<V> {
    private final int capacity;
    private final ReferenceQueue<Object> queue = new ReferenceQueue<>();
    private final Map<Key, V> values = new HashMap<>();
    private long rejected;

    BoundedWeakIdentityMap(int capacity) { this.capacity = capacity; }

    synchronized V get(Object key) {
        purge();
        return key == null ? null : values.get(new Key(key, null));
    }

    synchronized boolean put(Object key, V value) {
        purge();
        if (key == null || value == null) return false;
        Key ref = new Key(key, queue);
        if (!values.containsKey(ref) && values.size() >= capacity) {
            expungeCleared();
            if (values.size() >= capacity) {
                rejected++;
                return false;
            }
        }
        values.put(ref, value);
        return true;
    }

    synchronized V remove(Object key) {
        purge();
        return key == null ? null : values.remove(new Key(key, null));
    }

    synchronized int size() { purge(); expungeCleared(); return values.size(); }
    synchronized long rejected() { return rejected; }
    synchronized void clear() { values.clear(); purge(); rejected = 0; }
    private void purge() {
        Reference<?> ref;
        while ((ref = queue.poll()) != null) values.remove(ref);
    }

    /**
     * Removes entries whose weak references have already been cleared by GC even if the
     * {@code ReferenceHandler} thread has not yet enqueued them onto {@link #queue}.
     */
    private void expungeCleared() {
        values.keySet().removeIf(key -> key.get() == null);
    }

    private static final class Key extends WeakReference<Object> {
        private final int hash;
        Key(Object object, ReferenceQueue<Object> queue) {
            super(object, queue);
            hash = System.identityHashCode(object);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            Object object = get();
            return object != null && other instanceof Key && object == ((Key) other).get();
        }
    }
}
