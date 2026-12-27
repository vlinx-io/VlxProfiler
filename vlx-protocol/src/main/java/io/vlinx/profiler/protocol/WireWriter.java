package io.vlinx.profiler.protocol;

/**
 * Serializes Call Tree and Flame Graph views into the {@link WireFormat} binary representation.
 *
 * <p>Usage: call {@link #beginPayload(int)} to select the payload type, populate scalar and
 * columnar sections in any order, then call {@link #toByteArray()} to assemble the final buffer.
 *
 * <h2>Per-Section Buffers</h2>
 *
 * <p>Columnar layout groups values of each column contiguously, whereas the server traverses the
 * Call Tree node by node, emitting seven column values per node. Buffering each section
 * independently avoids traversing a multi-hundred-thousand-node tree seven times at the modest
 * cost of a few byte-array resizes.
 *
 * <h2>Allocation-Free Hot Path</h2>
 *
 * <p>Per-node work reduces to appending varint bytes into {@code byte[]} buffers and probing an
 * open-addressing string table (avoiding {@code HashMap<String, Integer>} boxing overhead).
 *
 * <p>Method strings also maintain a direct array cache indexed by {@code methodKey}
 * ({@link #cachedMethodName(int)}), avoiding repeated {@code className + "." + methodName}
 * string concatenations when the same method appears across many Call Tree branches.
 */
public final class WireWriter {

    /** Buffered state for a single output section. */
    private static final class Section {
        int id;
        int encoding;
        byte[] buf;
        int len;
        /** Element count for array/string sections; unused for scalar sections. */
        int count;

        Section(int id, int encoding, int capacity) {
            this.id = id;
            this.encoding = encoding;
            this.buf = new byte[capacity];
        }
    }

    private int payloadType = -1;
    private Section[] sections = new Section[16];
    private int sectionCount;

    // ---- Open-addressing string pool ----
    private String[] poolKeys = new String[1024];
    private int[] poolIds = new int[1024];
    private int poolMask = 1023;
    private int poolSize;
    /** Strings in insertion order, matching the serialized order in {@link WireFormat#SEC_STRINGS}. */
    private String[] poolOrder = new String[256];
    private Section stringSection;

    /** Per-methodKey string pool index caches; {@code -1} means not yet cached. */
    private int[] methodNameCache;
    private int[] methodSigCache;
    private int[] methodClsCache;

    public WireWriter() {
    }

    /**
     * Resets the writer for a new payload.
     *
     * @param payloadType {@link WireFormat#PAYLOAD_CALL_TREE} or
     *                    {@link WireFormat#PAYLOAD_FLAME}
     */
    public WireWriter beginPayload(int payloadType) {
        this.payloadType = payloadType;
        this.sectionCount = 0;
        this.poolSize = 0;
        this.stringSection = null;
        java.util.Arrays.fill(poolKeys, null);
        return this;
    }

    // ---------------- Scalar sections ----------------

    /** Writes a 64-bit little-endian integer scalar section. */
    public WireWriter u64(int sectionId, long value) {
        Section s = newSection(sectionId, WireFormat.ENC_U64, 8);
        for (int i = 0; i < 8; i++) {
            s.buf[s.len++] = (byte) (value >>> (i * 8));
        }
        return this;
    }

    /** Writes a boolean scalar section. */
    public WireWriter bool(int sectionId, boolean value) {
        Section s = newSection(sectionId, WireFormat.ENC_BOOL, 1);
        s.buf[s.len++] = (byte) (value ? 1 : 0);
        return this;
    }

    // ---------------- Column sections ----------------

    /**
     * Opens an unsigned varint column and returns its column handle for {@link #push(int, long)}.
     *
     * @param expectedCount estimated element count used only to size the initial buffer
     */
    public int uvarintColumn(int sectionId, int expectedCount) {
        newSection(sectionId, WireFormat.ENC_UVARINT, Math.max(64, expectedCount * 2));
        return sectionCount - 1;
    }

    /** Opens a signed zigzag varint column (used when negative values such as {@code -1} parent indices occur). */
    public int zvarintColumn(int sectionId, int expectedCount) {
        newSection(sectionId, WireFormat.ENC_ZVARINT, Math.max(64, expectedCount * 2));
        return sectionCount - 1;
    }

    /**
     * Appends one value to {@code column}.
     *
     * <p>Unsigned columns require non-negative values; signed columns apply zigzag encoding.
     * No per-element sign check is performed on this hot path because column encodings are fixed
     * statically by schema and verified by value-for-value JSON parity tests.
     */
    public void push(int column, long value) {
        Section s = sections[column];
        long v = s.encoding == WireFormat.ENC_ZVARINT ? VarInt.zigzagEncode(value) : value;
        ensure(s, 10);
        int len = s.len;
        byte[] buf = s.buf;
        while ((v & ~0x7FL) != 0) {
            buf[len++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        buf[len++] = (byte) v;
        s.len = len;
        s.count++;
    }

    // ---------------- String pool ----------------

    /**
     * Interns {@code value} in the string pool and returns its 0-based insertion index.
     *
     * <p>{@code null} is normalized to {@code ""} to match JSON output conventions.
     */
    public int intern(String value) {
        String s = value == null ? "" : value;
        int mask = poolMask;
        int i = (hash(s)) & mask;
        while (poolKeys[i] != null) {
            if (poolKeys[i].equals(s)) {
                return poolIds[i];
            }
            i = (i + 1) & mask;
        }
        int id = poolSize++;
        poolKeys[i] = s;
        poolIds[i] = id;
        if (id == poolOrder.length) {
            poolOrder = java.util.Arrays.copyOf(poolOrder, poolOrder.length * 2);
        }
        poolOrder[id] = s;
        // Grow at >50% load factor to keep linear-probing chains short.
        if (poolSize * 2 > poolKeys.length) {
            rehash();
        }
        return id;
    }

    /**
     * Prepares per-methodKey lookup arrays for caching interned method display strings.
     *
     * @param methodCount number of entries in the method table
     */
    public void prepareMethodCache(int methodCount) {
        if (methodNameCache == null || methodNameCache.length < methodCount) {
            methodNameCache = new int[methodCount];
            methodSigCache = new int[methodCount];
            methodClsCache = new int[methodCount];
        }
        java.util.Arrays.fill(methodNameCache, 0, methodCount, -1);
        java.util.Arrays.fill(methodSigCache, 0, methodCount, -1);
        java.util.Arrays.fill(methodClsCache, 0, methodCount, -1);
    }

    /**
     * Looks up a previously cached string-pool index for {@code methodKey}'s display name.
     *
     * <p>Designed as a separate lookup-before-format pair so callers avoid allocating
     * {@code dottedClassName + "." + methodName} strings on cache hits.
     *
     * @return cached string pool index, or {@code -1} if uncached or {@link #prepareMethodCache(int)} was not called
     */
    public int cachedMethodName(int methodKey) {
        return lookup(methodNameCache, methodKey);
    }

    /** Records the string-pool index for {@code methodKey}'s display name. */
    public void putMethodName(int methodKey, int stringId) {
        store(methodNameCache, methodKey, stringId);
    }

    /** Looks up a previously cached string-pool index for {@code methodKey}'s signature. */
    public int cachedMethodSig(int methodKey) {
        return lookup(methodSigCache, methodKey);
    }

    public void putMethodSig(int methodKey, int stringId) {
        store(methodSigCache, methodKey, stringId);
    }

    /** Looks up a previously cached string-pool index for {@code methodKey}'s class name. */
    public int cachedMethodCls(int methodKey) {
        return lookup(methodClsCache, methodKey);
    }

    public void putMethodCls(int methodKey, int stringId) {
        store(methodClsCache, methodKey, stringId);
    }

    private static int lookup(int[] cache, int methodKey) {
        if (cache == null || methodKey < 0 || methodKey >= cache.length) {
            return -1;
        }
        return cache[methodKey];
    }

    private static void store(int[] cache, int methodKey, int stringId) {
        if (cache == null || methodKey < 0 || methodKey >= cache.length) {
            return;
        }
        cache[methodKey] = stringId;
    }

    // ---------------- Output assembly ----------------

    /**
     * Assembles the complete wire payload into a byte array.
     *
     * <p>The string pool section is flushed here in insertion order after all {@link #intern}
     * calls have completed so pool indices align directly with decoded array indices.
     */
    public byte[] toByteArray() {
        if (payloadType < 0) {
            throw new IllegalStateException("beginPayload() must be called before toByteArray()");
        }
        flushStrings();

        int total = WireFormat.HEADER_SIZE + WireFormat.SECTION_ENTRY_SIZE * sectionCount;
        for (int i = 0; i < sectionCount; i++) {
            total += sectionBodyLength(sections[i]);
        }
        byte[] out = new byte[total];
        int p = 0;
        out[p++] = WireFormat.MAGIC_0;
        out[p++] = WireFormat.MAGIC_1;
        out[p++] = WireFormat.MAGIC_2;
        out[p++] = WireFormat.MAGIC_3;
        out[p++] = (byte) WireFormat.VERSION_MAJOR;
        out[p++] = (byte) WireFormat.VERSION_MINOR;
        p = putU16(out, p, payloadType);
        p = putU32(out, p, sectionCount);
        p = putU32(out, p, 0);

        for (int i = 0; i < sectionCount; i++) {
            Section s = sections[i];
            p = putU32(out, p, s.id);
            p = putU32(out, p, s.encoding);
            p = putU32(out, p, sectionBodyLength(s));
        }
        for (int i = 0; i < sectionCount; i++) {
            Section s = sections[i];
            if (hasCountPrefix(s)) {
                p = VarInt.writeUnsigned(out, p, s.count);
            }
            System.arraycopy(s.buf, 0, out, p, s.len);
            p += s.len;
        }
        if (p != total) {
            throw new IllegalStateException("Computed payload length " + total + " does not match written bytes " + p);
        }
        return out;
    }

    /** Approximate byte size accumulated so far (excluding an unflushed string pool), for logging and diagnostics. */
    public int size() {
        int total = WireFormat.HEADER_SIZE + WireFormat.SECTION_ENTRY_SIZE * sectionCount;
        for (int i = 0; i < sectionCount; i++) {
            total += sectionBodyLength(sections[i]);
        }
        return total;
    }

    // ---------------- Internals ----------------

    private static boolean hasCountPrefix(Section s) {
        return s.encoding == WireFormat.ENC_UVARINT || s.encoding == WireFormat.ENC_ZVARINT
                || s.encoding == WireFormat.ENC_STRINGS;
    }

    private static int sectionBodyLength(Section s) {
        return hasCountPrefix(s) ? VarInt.unsignedSize(s.count) + s.len : s.len;
    }

    private void flushStrings() {
        if (stringSection != null || poolSize == 0) {
            return;
        }
        // Estimate capacity assuming predominantly ASCII method/class identifiers plus length prefix.
        int estimate = 0;
        for (int i = 0; i < poolSize; i++) {
            estimate += poolOrder[i].length() + 2;
        }
        Section s = newSection(WireFormat.SEC_STRINGS, WireFormat.ENC_STRINGS, Math.max(64, estimate));
        s.count = poolSize;
        for (int i = 0; i < poolSize; i++) {
            byte[] utf8 = poolOrder[i].getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ensure(s, 10 + utf8.length);
            s.len = VarInt.writeUnsigned(s.buf, s.len, utf8.length);
            System.arraycopy(utf8, 0, s.buf, s.len, utf8.length);
            s.len += utf8.length;
        }
        stringSection = s;
    }

    private Section newSection(int id, int encoding, int capacity) {
        if (sectionCount == sections.length) {
            sections = java.util.Arrays.copyOf(sections, sections.length * 2);
        }
        Section s = new Section(id, encoding, capacity);
        sections[sectionCount++] = s;
        return s;
    }

    private static void ensure(Section s, int extra) {
        if (s.len + extra <= s.buf.length) {
            return;
        }
        int cap = s.buf.length;
        while (cap < s.len + extra) {
            cap = cap + (cap >> 1) + 64;
        }
        byte[] bigger = new byte[cap];
        System.arraycopy(s.buf, 0, bigger, 0, s.len);
        s.buf = bigger;
    }

    private void rehash() {
        String[] oldKeys = poolKeys;
        int[] oldIds = poolIds;
        poolKeys = new String[oldKeys.length * 2];
        poolIds = new int[oldKeys.length * 2];
        poolMask = poolKeys.length - 1;
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldKeys[i] == null) {
                continue;
            }
            int j = hash(oldKeys[i]) & poolMask;
            while (poolKeys[j] != null) {
                j = (j + 1) & poolMask;
            }
            poolKeys[j] = oldKeys[i];
            poolIds[j] = oldIds[i];
        }
    }

    /**
     * Mixes high hash bits into low bits (same spread step as {@link java.util.HashMap}) so
     * qualified method names sharing long package prefixes distribute evenly across power-of-two
     * table masks.
     */
    private static int hash(String s) {
        int h = s.hashCode();
        return (h ^ (h >>> 16)) & 0x7FFFFFFF;
    }

    private static int putU16(byte[] out, int p, int v) {
        out[p] = (byte) v;
        out[p + 1] = (byte) (v >>> 8);
        return p + 2;
    }

    private static int putU32(byte[] out, int p, int v) {
        out[p] = (byte) v;
        out[p + 1] = (byte) (v >>> 8);
        out[p + 2] = (byte) (v >>> 16);
        out[p + 3] = (byte) (v >>> 24);
        return p + 4;
    }
}
