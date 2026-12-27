package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.AgentLog;

import java.util.ArrayList;
import java.util.List;

/**
 * Loads user-defined probe definitions, validates safety guards, and registers them in {@link ProbeRegistry}.
 *
 * <p>Malformed or unreadable probe definitions affect only the probe itself and never abort target
 * application startup. All rejected definitions emit explicit error logs so silent misconfigurations
 * are not mistaken for absence of events.
 */
public final class CustomProbeLoader {

    private CustomProbeLoader() {
    }

    /**
     * @param file   path specified via {@code probefile=}, or {@code null} if unset
     * @param inline inline definition specified via {@code probe=}, or {@code null} if unset
     * @return list of custom probes actually registered
     */
    public static List<CustomProbe> load(String file, String inline, ProbeRegistry registry) {
        List<ProbeDefinition> definitions = new ArrayList<>();
        if (file != null && !file.isEmpty()) {
            try {
                definitions.addAll(ProbeDefinitionParser.parseFile(file));
            } catch (ProbeDefinitionException e) {
                AgentLog.error("Failed to read probe definition file: " + e.getMessage()
                        + ". No probes from this file were registered");
            }
        }
        if (inline != null && !inline.isEmpty()) {
            try {
                definitions.addAll(ProbeDefinitionParser.parseInline(inline));
            } catch (ProbeDefinitionException e) {
                AgentLog.error("Failed to parse inline probe definition: " + e.getMessage());
            }
        }

        List<CustomProbe> probes = new ArrayList<>();
        for (ProbeDefinition definition : definitions) {
            CustomProbe probe = accept(definition, registry);
            if (probe != null) {
                registry.register(probe);
                probes.add(probe);
                AgentLog.info("Custom probe " + definition.name() + " ("
                        + definition.displayName() + ") registered: matching " + definition.classes()
                        + " with " + definition.methods().size() + " rule(s)"
                        + (definition.isSplit() ? " (including split rules)" : ""));
            }
        }
        return probes;
    }

    /**
     * Register an annotation-driven probe scanner.
     *
     * <p>An explicit package scope (e.g. {@code annotations=com.example.**}) is mandatory so the
     * agent does not parse bytecode for every class loaded during target application startup.
     *
     * @return registered {@link AnnotationProbe}, or {@code null} if not registered
     */
    public static AnnotationProbe loadAnnotated(String scopePattern, ProbeRegistry registry) {
        if (scopePattern == null || scopePattern.isEmpty()) {
            return null;
        }
        if ("true".equalsIgnoreCase(scopePattern)) {
            AgentLog.error("annotations= requires an explicit package scope such as "
                    + "annotations=com.example.**; unscoped scanning would parse bytecode for "
                    + "tens of thousands of classes during startup");
            return null;
        }
        ClassMatcher scope;
        try {
            scope = ClassMatcher.compile(scopePattern);
        } catch (IllegalArgumentException e) {
            AgentLog.error("Invalid annotations= scope: " + e.getMessage());
            return null;
        }
        String forbidden = ProbeGuard.conflictOf(scope);
        if (forbidden != null) {
            AgentLog.error("annotations=" + scopePattern + " overlaps restricted package " + forbidden
                    + ", which cannot be instrumented. " + ProbeGuard.reasonFor(forbidden));
            return null;
        }
        AnnotationProbe probe = new AnnotationProbe(scope, registry);
        registry.register(probe);
        AgentLog.info("Annotation probe enabled for @VlxProbe methods under " + scopePattern
                + "; concrete probes are registered when annotated methods are first loaded");
        return probe;
    }

    /** Validate whether {@code definition} can be safely registered; log clear reasons on rejection. */
    private static CustomProbe accept(ProbeDefinition definition, ProbeRegistry registry) {
        String forbidden = ProbeGuard.conflictOf(definition.classes());
        if (forbidden != null) {
            AgentLog.error("Probe " + definition.name() + " (" + definition.origin()
                    + ") skipped: pattern " + definition.classes() + " overlaps restricted package "
                    + forbidden + ", which cannot be instrumented. "
                    + ProbeGuard.reasonFor(forbidden));
            return null;
        }
        if (registry.contains(definition.name())) {
            AgentLog.error("Probe " + definition.name() + " (" + definition.origin()
                    + ") skipped: probe name is already registered. Probe names identify toggles and "
                    + "snapshot records and must be unique");
            return null;
        }
        return new CustomProbe(definition);
    }

    /**
     * Publish static custom-probe metadata to native snapshot META at startup.
     *
     * <p>Resolution timing counters are published later at shutdown via {@link #publishResolveStats}.
     */
    public static void publishStats(List<CustomProbe> probes, ProbeRegistry registry) {
        for (CustomProbe probe : probes) {
            int id = registry.idOf(probe);
            ProbeNative.noteProbeStat(id, "custom", "true");
            // Publish custom event type labels (rule index -> intercepted method name) so multi-rule
            // definitions display human-readable method names rather than generic numeric event IDs.
            List<ProbeDefinition.MethodRule> rules = probe.definition().methods();
            for (int i = 0; i < rules.size(); i++) {
                ProbeNative.noteProbeStat(id, "event." + i, rules.get(i).method);
            }
        }
    }

    /** Publish measured payload-resolution overhead and failure counts at shutdown. */
    public static void publishResolveStats(List<CustomProbe> probes, ProbeRegistry registry) {
        for (CustomProbe probe : probes) {
            int id = registry.idOf(probe);
            ProbeNative.noteProbeStat(id, "resolveNanos", Long.toString(probe.resolveNanos()));
            ProbeNative.noteProbeStat(id, "resolveCalls", Long.toString(probe.resolveCalls()));
            ProbeNative.noteProbeStat(id, "resolveFailures",
                    Long.toString(probe.resolveFailures()));
            if (probe.resolveFailures() > 0) {
                AgentLog.warn("Custom probe " + probe.name() + " failed to resolve payload "
                        + probe.resolveFailures() + " time(s); those events will appear with empty "
                        + "payloads. Check earlier error logs for the unresolved getter step");
            }
        }
    }

    /**
     * Warn at shutdown about custom probes that matched zero methods so class or method name typos
     * are surfaced explicitly.
     */
    public static void reportIdle(List<CustomProbe> probes) {
        for (CustomProbe probe : probes) {
            if (probe.instrumentedMethods() == 0) {
                AgentLog.warn("Custom probe " + probe.name() + " matched 0 methods. "
                        + "Verify that classes pattern " + probe.definition().classes()
                        + " matches loaded classes and that method names in methods are spelled correctly");
            }
        }
    }
}
