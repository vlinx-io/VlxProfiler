package guide;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Scenario {@code leak}: login session cache.
 *
 * <p><b>Planted defect</b>: every login inserts a new session into {@link #SESSIONS} with no
 * removal path and no expiration policy. Each session object is small itself, but retains a 4 KB
 * user-profile cache array so heap occupancy grows linearly with request count and cannot be
 * reclaimed by GC.
 *
 * <p><b>Expected finding</b>: in the heap snapshot, the object with the largest Retained Size is
 * the {@code ConcurrentHashMap} at {@code SessionCache.SESSIONS}; in the class histogram, instance
 * counts of {@code byte[]} and {@code guide.SessionCache$Session} match the login count.
 *
 * <p><b>Proper fix</b>: enforce a bounded cache size and TTL, or remove sessions on logout.
 */
final class SessionCache {

    static final Map<String, Session> SESSIONS = new ConcurrentHashMap<>();

    private static final AtomicLong SEQ = new AtomicLong();

    private SessionCache() {
    }

    static String login(String user) {
        Waits.sleep(10); // Simulate password verification; without this, the cache grows to several GB in seconds and makes heap dumps unwieldy
        String token = user + "-" + SEQ.incrementAndGet();
        SESSIONS.put(token, new Session(user, new byte[4096]));
        return token;
    }

    static int size() {
        return SESSIONS.size();
    }

    static final class Session {
        final String user;
        final byte[] profileCache;
        final long createdAt = System.currentTimeMillis();

        Session(String user, byte[] profileCache) {
            this.user = user;
            this.profileCache = profileCache;
        }
    }
}
