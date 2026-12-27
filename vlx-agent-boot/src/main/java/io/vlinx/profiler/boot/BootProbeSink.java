package io.vlinx.profiler.boot;

/**
 * Callback bridge forwarding probe events from the bootstrap class loader to the agent class loader.
 *
 * <p>Class visibility only works in one direction: the bootstrap class loader is the ancestor
 * of all other class loaders and cannot see classes on child loaders, whereas agent classes can
 * see bootstrap classes. Therefore, <b>the interface is defined in this bootstrap JAR and
 * implemented on the agent side</b>, where the agent reflectively registers its implementation
 * via {@link BootProbeRuntime#setSink}.
 *
 * <p>Referencing any agent-side class name from bootstrap code would immediately trigger
 * {@link NoClassDefFoundError} deep inside instrumented JDK methods such as
 * {@code FileInputStream.read}, so no agent class name may appear in this JAR.
 *
 * <p>Method signatures mirror the agent-side {@code ProbeRuntime} one-for-one: the bootstrap
 * layer performs only the recording guard check, leaving nesting depth counters, throttling,
 * payload normalization, and event serialization to the single agent-side implementation.
 */
public interface BootProbeSink {

    /** Class-load entry hook. Returns {@code 0} when not recorded, or a negative token for same-loader wrapper frames. */
    default long onClassLoadEnter(Object loader, String name, boolean cached) { return 0; }

    /** Class-load exit hook; {@code result} or {@code error} comes directly from the original load path without extra loading. */
    default void onClassLoadExit(long token, Class<?> result, Throwable error) { }

    /** Method entry with an explicit payload string. Returns an event token, or {@code 0} if not recorded. */
    long onEnter(int probeId, int eventType, String payload);

    /** Method entry whose payload string is extracted from {@code source}. */
    long onEnterObject(int probeId, int eventType, Object source);

    /** Method entry using a payload string previously attached to {@code receiver}. */
    long onEnterAttached(int probeId, int eventType, Object receiver);

    /** Method exit hook; {@code threw} indicates whether the method exited via an exception. */
    void onExit(int probeId, int eventType, long token, boolean threw);

    /** Associates a payload string with {@code target} for subsequent events on that instance. */
    void onAttachPayload(int probeId, Object target, String payload);

    /** Associates a payload string derived from one or two argument objects with {@code target}. */
    void onAttachPayloadObject(int probeId, Object target, Object first, Object second);
}
