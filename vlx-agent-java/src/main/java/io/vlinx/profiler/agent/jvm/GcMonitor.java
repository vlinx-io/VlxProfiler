package io.vlinx.profiler.agent.jvm;

import io.vlinx.profiler.agent.AgentLog;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;

/**
 * Listens to JMX GC notifications and forwards collector details and heap usage to the native agent.
 *
 * <h2>Split Responsibility with Native JVMTI Callbacks</h2>
 *
 * <p>The native agent subscribes to JVMTI {@code GarbageCollectionStart} and
 * {@code GarbageCollectionFinish} callbacks for nanosecond-accurate pause timing. However, JVMTI
 * restricts what functions may be called inside GC callbacks, so collector names, GC causes, and
 * before/after heap occupancy cannot be queried there. Those details are exposed via
 * {@link GarbageCollectorMXBean} notifications on the Java side and matched by timestamp when
 * writing the snapshot.
 *
 * <h2>No Compile-Time Dependency on {@code com.sun.management}</h2>
 *
 * <p>Rather than calling {@code GarbageCollectionNotificationInfo.from(cd)} from the
 * {@code jdk.management} module (which might not be present in minimal runtime images), this
 * monitor reads the standard {@link CompositeData} keys directly.
 */
public final class GcMonitor {

    /** Value of {@code GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION}. */
    private static final String GC_NOTIFICATION = "com.sun.management.gc.notification";

    /** Maximum wait time on JVM shutdown for trailing asynchronous GC notifications to arrive. */
    private static final long DRAIN_MILLIS = 500;

    private final java.lang.management.RuntimeMXBean runtime;

    /** Per-collector count of notifications received since listener registration. */
    private final Map<String, AtomicLong> received = new ConcurrentHashMap<>();

    private GcMonitor(java.lang.management.RuntimeMXBean runtime) {
        this.runtime = runtime;
    }

    /**
     * Installs GC notification listeners if the native agent is available and the JVM's GC beans
     * emit notifications.
     *
     * @return number of garbage collectors with listeners attached
     */
    public static int install() {
        if (!JvmNative.isAvailable()) {
            return 0;
        }
        GcMonitor monitor;
        try {
            monitor = new GcMonitor(ManagementFactory.getRuntimeMXBean());
        } catch (Throwable t) {
            AgentLog.debug("Failed to obtain RuntimeMXBean; GC notification timeline unavailable: " + t);
            return 0;
        }

        int attached = 0;
        List<GarbageCollectorMXBean> watched = new ArrayList<>();
        List<Long> baselines = new ArrayList<>();
        List<GarbageCollectorMXBean> beans;
        try {
            beans = ManagementFactory.getGarbageCollectorMXBeans();
        } catch (Throwable t) {
            AgentLog.debug("Failed to obtain GarbageCollectorMXBeans: " + t);
            return 0;
        }
        for (GarbageCollectorMXBean bean : beans) {
            if (!(bean instanceof NotificationEmitter)) {
                // Some JVMs expose GC beans without notification emitters; native pause timing
                // still works without collector metadata.
                continue;
            }
            try {
                long baseline = bean.getCollectionCount();
                NotificationListener listener = monitor::onNotification;
                ((NotificationEmitter) bean).addNotificationListener(listener,
                        n -> GC_NOTIFICATION.equals(n.getType()), null);
                monitor.received.putIfAbsent(bean.getName(), new AtomicLong());
                watched.add(bean);
                baselines.add(baseline);
                attached++;
            } catch (Throwable t) {
                AgentLog.debug("Failed to attach GC notification listener to " + bean.getName() + ": " + t);
            }
        }
        if (attached > 0) {
            AgentLog.info("Attached GC notification listeners to " + attached + " garbage collector(s)");
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> monitor.drain(watched, baselines),
                        "vlx-gc-notification-drain"));
            } catch (Throwable t) {
                AgentLog.debug("Failed to register GC notification drain shutdown hook: " + t);
            }
        }
        return attached;
    }

    /**
     * Waits up to {@link #DRAIN_MILLIS} before JVM exit for asynchronous JMX notifications to
     * catch up with each collector's collection count delta, so trailing collections (e.g. a final
     * {@code System.gc()}) retain collector names and heap usage in the shutdown snapshot.
     */
    private void drain(List<GarbageCollectorMXBean> beans, List<Long> baselines) {
        long deadline = System.nanoTime() + DRAIN_MILLIS * 1_000_000L;
        while (true) {
            boolean caughtUp = true;
            for (int i = 0; i < beans.size(); i++) {
                GarbageCollectorMXBean bean = beans.get(i);
                AtomicLong seen = received.get(bean.getName());
                if (seen != null && seen.get() < bean.getCollectionCount() - baselines.get(i)) {
                    caughtUp = false;
                    break;
                }
            }
            if (caughtUp) {
                return;
            }
            if (System.nanoTime() >= deadline) {
                AgentLog.debug("Timed out waiting for pending GC notifications before shutdown; "
                        + "final GC events may lack details");
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Handles an incoming GC notification on the JMX notification dispatcher thread.
     *
     * <p>Must never throw; an uncaught exception would cause JMX to unregister the listener.
     */
    private void onNotification(Notification notification, Object handback) {
        try {
            Object data = notification.getUserData();
            if (!(data instanceof CompositeData)) {
                return;
            }
            CompositeData root = (CompositeData) data;
            String name = str(root, "gcName");
            AtomicLong seen = name == null ? null : received.get(name);
            if (seen != null) {
                seen.incrementAndGet();
            }
            String cause = str(root, "gcCause");
            String action = str(root, "gcAction");
            Object info = get(root, "gcInfo");
            if (!(info instanceof CompositeData)) {
                return;
            }
            CompositeData gcInfo = (CompositeData) info;
            long startMillis = num(gcInfo, "startTime");
            long durationMillis = num(gcInfo, "duration");
            long before = usedOf(gcInfo, "memoryUsageBeforeGc");
            long after = usedOf(gcInfo, "memoryUsageAfterGc");

            // Classify full/major GC from the standard gcAction string rather than collector-specific names.
            boolean full = action != null && action.contains("major");

            // Convert startTime (milliseconds since JVM startup) to the native timeline by sampling
            // both clocks upon notification arrival rather than relying on a fixed startup offset.
            long nowNanos = JvmNative.nowNanos();
            long nowUptimeMillis = runtime.getUptime();
            long startNanos = nowNanos - (nowUptimeMillis - startMillis) * 1_000_000L;
            JvmNative.recordGcDetail(name, cause, startNanos, durationMillis * 1_000_000L,
                    before, after, full);
        } catch (Throwable ignored) {
            // Swallow malformed notification payloads so JMX never detaches this listener.
        }
    }

    /**
     * Sums {@code used} bytes across all memory pools (Eden, Survivor, Old, etc.) in a GC usage
     * table to produce a single total heap occupancy value.
     */
    private static long usedOf(CompositeData gcInfo, String key) {
        Object value = get(gcInfo, key);
        if (!(value instanceof javax.management.openmbean.TabularData)) {
            return 0;
        }
        long total = 0;
        for (Object row : ((javax.management.openmbean.TabularData) value).values()) {
            if (!(row instanceof CompositeData)) {
                continue;
            }
            Object usage = get((CompositeData) row, "value");
            if (usage instanceof CompositeData) {
                total += num((CompositeData) usage, "used");
            }
        }
        return total;
    }

    private static Object get(CompositeData data, String key) {
        try {
            return data.containsKey(key) ? data.get(key) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String str(CompositeData data, String key) {
        Object value = get(data, key);
        return value instanceof String ? (String) value : null;
    }

    private static long num(CompositeData data, String key) {
        Object value = get(data, key);
        return value instanceof Number ? ((Number) value).longValue() : 0;
    }
}
