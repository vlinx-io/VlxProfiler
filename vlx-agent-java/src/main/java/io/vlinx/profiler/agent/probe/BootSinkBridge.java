package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.boot.BootProbeSink;

/**
 * Bridges bootstrap-layer probe callbacks directly into the agent-side {@link ProbeRuntime} and
 * {@link ClassLoadingRuntime}.
 *
 * <p>Loaded by the agent class loader (which sees both {@link ProbeRuntime} and the
 * bootstrap-loaded {@link BootProbeSink} interface), ensuring bootstrap probes share the exact
 * same reentrancy guard, rate limiting, payload normalization, split context, and native event
 * recording pipeline as standard probes.
 */
public final class BootSinkBridge implements BootProbeSink {

    @Override
    public long onClassLoadEnter(Object loader, String name, boolean cached) {
        return ClassLoadingRuntime.enter(loader, name, cached);
    }

    @Override
    public void onClassLoadExit(long token, Class<?> result, Throwable error) {
        ClassLoadingRuntime.exit(token, result, error);
    }

    @Override
    public long onEnter(int probeId, int eventType, String payload) {
        return ProbeRuntime.onEnter(probeId, eventType, payload);
    }

    @Override
    public long onEnterObject(int probeId, int eventType, Object source) {
        return ProbeRuntime.onEnterObject(probeId, eventType, source);
    }

    @Override
    public long onEnterAttached(int probeId, int eventType, Object receiver) {
        return ProbeRuntime.onEnterAttached(probeId, eventType, receiver);
    }

    @Override
    public void onExit(int probeId, int eventType, long token, boolean threw) {
        ProbeRuntime.onExit(probeId, eventType, token, threw);
    }

    @Override
    public void onAttachPayload(int probeId, Object target, String payload) {
        ProbeRuntime.onAttachPayload(probeId, target, payload);
    }

    @Override
    public void onAttachPayloadObject(int probeId, Object target, Object first, Object second) {
        ProbeRuntime.onAttachPayloadObject(probeId, target, first, second);
    }
}
