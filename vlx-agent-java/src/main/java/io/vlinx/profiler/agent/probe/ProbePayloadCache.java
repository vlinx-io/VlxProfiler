package io.vlinx.profiler.agent.probe;

/**
 * Two-level cache mapping payload strings to native string-pool IDs, performing normalization on
 * cache misses.
 *
 * <p>Passing a 76-character SQL string across JNI takes ~90 ns whereas recording a primitive event
 * takes ~6 ns. Caching normalized template IDs on the Java side avoids JNI string crossings and
 * heap allocations on repeated executions.
 *
 * <h2>Two-Tier Cache Design</h2>
 *
 * <p><b>Level 1: per-thread identity cache</b> ({@code ==} reference check). Handles constant SQL
 * or URI literals that resolve to the same interned {@link String} instance. Keeping L1
 * thread-local allows zero-allocation, barrier-free updates on misses without tearing between
 * keys and IDs.
 *
 * <p><b>Level 2: shared normalized template cache</b>. Handles dynamically concatenated strings
 * that allocate a fresh {@link String} per call and always miss L1. Normalization writes into a
 * reusable thread-local {@code char[]} buffer and probes L2 without allocating a {@link String};
 * a {@link String} and immutable {@link TemplateEntry} are allocated only the first time a new
 * template shape is seen.
 *
 * <p>Both tiers use fixed-size direct-mapped slots (overwriting on collision). Evictions only
 * trigger a re-lookup; the native string pool deduplicates templates so a given template always
 * receives the same ID. Storing immutable {@code final}-field {@link TemplateEntry} objects in L2
 * guarantees lock-free publication safety under the Java Memory Model.
 */
final class ProbePayloadCache {

    /** No normalization; intern raw payload verbatim. */
    static final int KIND_RAW = 0;
    /** SQL literal normalization. */
    static final int KIND_SQL = 1;
    /** URL path normalization. */
    static final int KIND_URL = 2;
    /** Redis command and key normalization. */
    static final int KIND_REDIS = 3;
    /** File system path normalization. */
    static final int KIND_PATH = 4;
    /** Remote socket address normalization. */
    static final int KIND_ADDRESS = 5;
    /** Cassandra CQL normalization. */
    static final int KIND_CQL = 6;

    /** Number of L1 reference-cache slots per thread. */
    private static final int LOCAL_SLOTS = 16;
    /** Number of L2 normalized-template slots shared across threads. */
    private static final int TEMPLATE_SLOTS = 4096;

    private static final TemplateEntry[] BY_TEMPLATE = new TemplateEntry[TEMPLATE_SLOTS];

    /**
     * Thread-local scratch buffer for normalization plus the L1 identity cache
     * (~8 KB allocated lazily only on threads that execute instrumented probe calls).
     */
    private static final ThreadLocal<Local> LOCAL = ThreadLocal.withInitial(Local::new);

    /** Thread-private scratch state accessed solely by its owning thread. */
    private static final class Local {
        final char[] buffer = new char[SqlNormalizer.MAX_LENGTH];
        final String[] keys = new String[LOCAL_SLOTS];
        final int[] ids = new int[LOCAL_SLOTS];
    }

    /**
     * Reverse lookup table from template ID back to normalized template text.
     *
     * <p>Used when composing nested Call Tree split labels, where only the outer split's numeric
     * ID is on the stack. Queried only on split entry, never on the payload event hot path.
     */
    private static final int[] TEXT_IDS = new int[TEMPLATE_SLOTS];
    private static final String[] TEXT_VALUES = new String[TEMPLATE_SLOTS];

    /** Looks up normalized template text by numeric ID, or returns {@code null} if evicted/absent. */
    static String textOf(int id) {
        if (id <= 0) {
            return null;
        }
        int slot = mix(id) & (TEMPLATE_SLOTS - 1);
        return TEXT_IDS[slot] == id ? TEXT_VALUES[slot] : null;
    }

    private static void rememberText(int id, String text) {
        if (id <= 0 || text == null) {
            return;
        }
        int slot = mix(id) & (TEMPLATE_SLOTS - 1);
        TEXT_IDS[slot] = id;
        TEXT_VALUES[slot] = text;
    }

    /** Pluggable interner sink so unit tests can run without the native JVMTI agent attached. */
    private static volatile Interner interner = NativeInterner.INSTANCE;

    private ProbePayloadCache() {
    }

    /**
     * Returns the native string-pool template ID for {@code payload}, or 0 if {@code payload} is null.
     *
     * @param kind one of {@link #KIND_RAW}, {@link #KIND_SQL}, {@link #KIND_URL},
     *             {@link #KIND_REDIS}, {@link #KIND_PATH}, {@link #KIND_ADDRESS}, or {@link #KIND_CQL}
     */
    static int idOf(String payload, int kind) {
        if (payload == null) {
            return 0;
        }
        Local local = LOCAL.get();
        // Level 1: per-thread identity hit check.
        int slot = mix(System.identityHashCode(payload)) & (LOCAL_SLOTS - 1);
        if (local.keys[slot] == payload) {
            return local.ids[slot];
        }

        int id;
        if (kind != KIND_RAW) {
            id = templateIdOf(payload, local, kind);
        } else {
            id = interner.intern(payload);
            rememberText(id, payload);
        }
        // Store into thread-private L1 slots with plain assignments (no allocation, no barriers).
        local.keys[slot] = payload;
        local.ids[slot] = id;
        return id;
    }

    /** Normalizes {@code raw} into {@code local.buffer} and probes the shared L2 template table. */
    private static int templateIdOf(String raw, Local local, int kind) {
        char[] buf = local.buffer;
        int len;
        if (kind == KIND_URL) {
            len = UrlNormalizer.normalize(raw, buf);
        } else if (kind == KIND_REDIS) {
            len = RedisKeyNormalizer.normalize(raw, buf);
        } else if (kind == KIND_PATH) {
            len = PathNormalizer.normalize(raw, buf);
        } else if (kind == KIND_ADDRESS) {
            len = SocketAddressNormalizer.normalize(raw, buf);
        } else if (kind == KIND_CQL) {
            len = CqlNormalizer.normalize(raw, buf);
        } else {
            len = SqlNormalizer.normalize(raw, buf);
        }
        if (len <= 0) {
            return 0;
        }
        int slot = mix(hashOf(buf, len)) & (TEMPLATE_SLOTS - 1);
        TemplateEntry hit = BY_TEMPLATE[slot];
        if (hit != null && sameAs(buf, len, hit.template)) {
            return hit.id;
        }
        // Allocate template String only once per distinct template miss.
        String template = new String(buf, 0, len);
        int id = interner.intern(template);
        // Retain one raw statement sample alongside the normalized template.
        interner.noteSample(id, raw);
        BY_TEMPLATE[slot] = new TemplateEntry(template, id);
        rememberText(id, template);
        return id;
    }

    private static int hashOf(char[] buf, int len) {
        int h = 0;
        for (int i = 0; i < len; i++) {
            h = h * 31 + buf[i];
        }
        return h;
    }

    private static boolean sameAs(char[] buf, int len, String template) {
        if (template.length() != len) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            if (template.charAt(i) != buf[i]) {
                return false;
            }
        }
        return true;
    }

    /** Fibonacci hash mixer to spread poorly distributed low bits of identityHashCode. */
    private static int mix(int h) {
        h *= 0x9E3779B1;
        return h ^ (h >>> 16);
    }

    /** Clears shared L2 tables and the current thread's L1 slots (for unit tests only). */
    static void reset() {
        for (int i = 0; i < TEMPLATE_SLOTS; i++) {
            BY_TEMPLATE[i] = null;
            TEXT_IDS[i] = 0;
            TEXT_VALUES[i] = null;
        }
        Local local = LOCAL.get();
        for (int i = 0; i < LOCAL_SLOTS; i++) {
            local.keys[i] = null;
            local.ids[i] = 0;
        }
    }

    /** Overrides the template interner sink (for unit tests only). */
    static void setInterner(Interner replacement) {
        interner = replacement == null ? NativeInterner.INSTANCE : replacement;
    }

    /** Sink receiving normalized templates and raw sample strings. */
    interface Interner {
        int intern(String template);

        void noteSample(int templateId, String rawExample);
    }

    private static final class NativeInterner implements Interner {
        static final NativeInterner INSTANCE = new NativeInterner();

        @Override
        public int intern(String template) {
            return ProbeNative.internPayload(template);
        }

        @Override
        public void noteSample(int templateId, String rawExample) {
            ProbeNative.noteTemplateSample(templateId, rawExample);
        }
    }

    private static final class TemplateEntry {
        final String template;
        final int id;

        TemplateEntry(String template, int id) {
            this.template = template;
            this.id = id;
        }
    }
}
