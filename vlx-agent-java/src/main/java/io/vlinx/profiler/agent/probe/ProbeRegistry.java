package io.vlinx.profiler.agent.probe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Registry of all built-in and custom probes and their enabled state.
 *
 * <p>Modeled on JProfiler's probe architecture: covers core database and HTTP probes, messaging
 * and RPC middleware, bootstrap JDK I/O probes, and long-tail probes (Cassandra, Web Services, AI).
 *
 * <p>Probe IDs are assigned sequentially in registration order and remain immutable once assigned;
 * new probes are always appended so existing IDs within a snapshot never shift.
 */
public final class ProbeRegistry {

    private final Map<String, Probe> all = new LinkedHashMap<>();

    /**
     * Currently enabled probes.
     *
     * <p>Backed by a {@link CopyOnWriteArrayList} because annotation-driven probes may register
     * dynamically during class loading while {@code ProbeTransformer} is concurrently iterating
     * over enabled probes. Registration happens only a few dozen times at startup or first sight
     * of a probe annotation.
     */
    private final List<Probe> enabled = new CopyOnWriteArrayList<>();

    /**
     * Stable 0-based probe IDs assigned in registration order. Enabling or disabling probes never
     * reassigns IDs because every recorded event embeds its {@code probeId} for snapshot decoding.
     */
    private final Map<String, Integer> ids = new LinkedHashMap<>();

    /**
     * Fast class-prefix gate consulted on every class load before iterating individual probes.
     */
    private String[] prefixCache = new String[0];

    private ProbeRegistry() {
    }

    public static ProbeRegistry createDefault() {
        ProbeRegistry registry = new ProbeRegistry();
        registry.register(new JdbcProbe());
        registry.register(new HttpServerProbe());
        registry.register(new HttpClientProbe());
        registry.register(new JpaProbe());
        registry.register(new RedisProbe());
        registry.register(new MongoProbe());
        registry.register(new KafkaProbe());
        registry.register(new GrpcClientProbe());
        registry.register(new GrpcServerProbe());
        registry.register(new JmsProbe());
        // These five probes instrument bootstrap JDK classes and require appending the bootstrap
        // helper JAR first, so they stay disabled unless explicitly requested via probes=...
        registry.registerOptional(new FilesProbe());
        registry.registerOptional(new SocketsProbe());
        registry.registerOptional(new ProcessesProbe());
        registry.registerOptional(new JndiProbe());
        registry.registerOptional(new RmiProbe());
        // Third-party library probes require no bootstrap injection and incur zero cost when the
        // target libraries are absent from the application class path.
        registry.register(new CassandraProbe());
        registry.register(new WebServiceProbe());
        registry.register(new AiProbe());
        registry.rebuildCache();
        return registry;
    }

    /**
     * Registers and enables a probe (used by both built-in and custom probes), rebuilding the
     * fast prefix cache immediately so target classes are not skipped.
     */
    public synchronized void register(Probe probe) {
        all.put(probe.name(), probe);
        ids.putIfAbsent(probe.name(), ids.size());
        enabled.add(probe);
        rebuildCache();
    }

    /**
     * Registers a probe that is <b>disabled by default</b>: reserves its name and stable numeric ID
     * without adding it to the enabled list.
     *
     * <p>Used for {@code files}, {@code sockets}, {@code processes}, {@code jndi}, and {@code rmi},
     * which instrument JDK bootstrap classes via {@link BootstrapLayer} (an irreversible operation
     * with startup overhead that should only run when explicitly requested via {@code probes=...}).
     */
    public synchronized void registerOptional(Probe probe) {
        all.put(probe.name(), probe);
        ids.putIfAbsent(probe.name(), ids.size());
    }

    /** Returns {@code true} if a probe with {@code name} is already registered. */
    public synchronized boolean contains(String name) {
        return all.containsKey(name);
    }

    /** Returns the numeric ID of {@code probe}, or 0 if unregistered. */
    public synchronized int idOf(Probe probe) {
        Integer id = ids.get(probe.name());
        return id == null ? 0 : id;
    }

    /**
     * Publishes enabled probe IDs and display metadata to the native agent.
     */
    public synchronized void publishToNative() {
        for (Probe probe : enabled) {
            ProbeNative.registerProbe(idOf(probe), probe.name(), probe.displayName(),
                    probe.isSplit());
        }
    }

    /** Global payload normalization toggle; when disabled, all probes report raw payloads. */
    private boolean normalize = true;

    public void applyNormalization(boolean on) {
        this.normalize = on;
    }

    /** Returns a {@code probeId}-indexed boolean table indicating which enabled probes are Call Tree split probes. */
    public synchronized boolean[] splitProbes() {
        boolean[] splits = new boolean[maxProbeId() + 1];
        for (Probe probe : enabled) {
            splits[idOf(probe)] = probe.isSplit();
        }
        return splits;
    }

    /**
     * Returns a {@code probeId}-indexed array of {@link Probe#traceKind()} values, or an empty
     * array when {@code tracing} is {@code false} so the runtime fast-exits on length 0.
     *
     * <p>Stores whether each probe participates in Request Tracing; per-event direction is queried
     * via {@link Probe#traceKind(int)} for bidirectional probes such as JMS.
     */
    public synchronized int[] traceKinds(boolean tracing) {
        if (!tracing) {
            return new int[0];
        }
        int[] kinds = new int[maxProbeId() + 1];
        for (Probe probe : enabled) {
            kinds[idOf(probe)] = probe.traceKind();
        }
        return kinds;
    }

    /** Returns enabled Request Tracing boundary probe names annotated with direction for startup logging. */
    public synchronized List<String> traceBoundaryNames() {
        List<String> names = new ArrayList<>();
        for (Probe probe : enabled) {
            if (probe.traceKind() != Probe.TRACE_NONE) {
                names.add(probe.name() + traceDirection(probe));
            }
        }
        return names;
    }

    /**
     * Formats the trace header direction suffix ({@code (read)}, {@code (write)}, or {@code (read/write)})
     * across the probe's event types.
     */
    private static String traceDirection(Probe probe) {
        boolean reads = false;
        boolean writes = false;
        for (int eventType = 0; eventType < 8; eventType++) {
            int kind = probe.traceKind(eventType);
            reads |= kind == Probe.TRACE_SERVER;
            writes |= kind == Probe.TRACE_CLIENT || kind == Probe.TRACE_CLIENT_ELSEWHERE;
        }
        if (reads && writes) {
            return "(read/write)";
        }
        return reads ? "(read)" : "(write)";
    }

    /** Returns a {@code probeId}-indexed lookup table of enabled {@link Probe} instances for {@code resolvePayload}. */
    public synchronized Probe[] payloadResolvers() {
        Probe[] resolvers = new Probe[maxProbeId() + 1];
        for (Probe probe : enabled) {
            resolvers[idOf(probe)] = probe;
        }
        return resolvers;
    }

    private int maxProbeId() {
        int max = 0;
        for (Probe probe : enabled) {
            max = Math.max(max, idOf(probe));
        }
        return max;
    }

    /** Returns a {@code probeId}-indexed array of payload normalization kinds for runtime dispatch. */
    public synchronized int[] payloadKinds() {
        int[] kinds = new int[maxProbeId() + 1];
        for (Probe probe : enabled) {
            kinds[idOf(probe)] = normalize ? probe.payloadKind() : ProbePayloadCache.KIND_RAW;
        }
        return kinds;
    }

    public synchronized void enableOnly(String[] names) {
        List<String> wanted = Arrays.asList(names);
        enabled.clear();
        for (Map.Entry<String, Probe> entry : all.entrySet()) {
            if (wanted.contains(entry.getKey())) {
                enabled.add(entry.getValue());
            }
        }
        rebuildCache();
    }

    private void rebuildCache() {
        List<String> prefixes = new ArrayList<>();
        for (Probe probe : enabled) {
            if (probe instanceof PrefixHinted) {
                prefixes.addAll(Arrays.asList(((PrefixHinted) probe).classPrefixes()));
            }
        }
        prefixCache = prefixes.toArray(new String[0]);
    }

    /**
     * Fast pre-filter checking whether {@code internalClassName} matches any enabled probe prefix.
     *
     * <p>Returning {@code true} indicates individual probes should be queried; returning
     * {@code false} skips transformation immediately.
     */
    public boolean mightMatch(String internalClassName) {
        if (internalClassName == null) {
            return false;
        }
        for (String prefix : prefixCache) {
            if (internalClassName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    public List<Probe> enabledProbes() {
        return enabled;
    }

    public String enabledNames() {
        if (enabled.isEmpty()) {
            return "(none)";
        }
        StringBuilder sb = new StringBuilder();
        for (Probe probe : enabled) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(probe.displayName());
        }
        return sb.toString();
    }

    /**
     * Returns {@code true} if any enabled probe implements {@link BootstrapZoned} and therefore
     * requires installing {@link BootstrapLayer} on the bootstrap class path at startup.
     */
    public synchronized boolean needsBootstrapLayer() {
        for (Probe probe : enabled) {
            if (probe instanceof BootstrapZoned) {
                return true;
            }
        }
        return false;
    }

    /**
     * Marker interface implemented by probes that instrument classes loaded by the bootstrap class
     * loader ({@code files}, {@code sockets}, {@code processes}, {@code jndi}, {@code rmi}).
     */
    public interface BootstrapZoned {
    }

    /** Implemented by probes that advertise package prefixes for the fast class-load pre-filter. */
    public interface PrefixHinted {
        String[] classPrefixes();
    }
}
