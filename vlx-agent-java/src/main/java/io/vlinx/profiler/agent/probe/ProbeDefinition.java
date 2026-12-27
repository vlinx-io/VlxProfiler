package io.vlinx.profiler.agent.probe;

import java.util.ArrayList;
import java.util.List;

/**
 * Declarative definition of a custom probe: which classes and methods to intercept and what
 * payload or Call Tree split to record.
 *
 * <p>Both YAML configuration files and inline CLI arguments parse into this single representation
 * and run through identical validation rules so behavior never diverges between the two forms.
 */
public final class ProbeDefinition {

    /** Payload recording rule: records duration and an optional payload description at call sites. */
    public static final int KIND_PAYLOAD = 0;
    /** Call Tree split rule: partitions the Call Tree by the resolved payload at entry points. */
    public static final int KIND_SPLIT = 1;

    private final String name;
    private final String displayName;
    private final ClassMatcher classes;
    private final int payloadKind;
    private final List<MethodRule> methods;
    /** Source location of this definition (e.g. {@code probes.yaml line 3}) for diagnostics. */
    private final String origin;

    ProbeDefinition(String name, String displayName, ClassMatcher classes, int payloadKind,
                    List<MethodRule> methods, String origin) {
        this.name = name;
        this.displayName = displayName;
        this.classes = classes;
        this.payloadKind = payloadKind;
        this.methods = methods;
        this.origin = origin;
    }

    public String name() {
        return name;
    }

    public String displayName() {
        return displayName;
    }

    public ClassMatcher classes() {
        return classes;
    }

    /** Payload normalization kind ({@link ProbePayloadCache}'s {@code KIND_*} constants). */
    public int payloadKind() {
        return payloadKind;
    }

    public List<MethodRule> methods() {
        return methods;
    }

    public String origin() {
        return origin;
    }

    /** Returns {@code true} if at least one method rule in this probe is a Call Tree split rule. */
    public boolean isSplit() {
        for (MethodRule rule : methods) {
            if (rule.kind == KIND_SPLIT) {
                return true;
            }
        }
        return false;
    }

    /** Interception rule for a single method name. */
    public static final class MethodRule {
        /** Exact target method name. */
        public final String method;
        /** Rule kind ({@link #KIND_PAYLOAD} or {@link #KIND_SPLIT}). */
        public final int kind;
        /** Optional payload accessor chain, or {@code null} to record duration only. */
        public final PayloadChain payload;
        /** Source location of this rule for error reporting. */
        public final String origin;

        public MethodRule(String method, int kind, PayloadChain payload, String origin) {
            this.method = method;
            this.kind = kind;
            this.payload = payload;
            this.origin = origin;
        }
    }

    /** Accumulates parsed fields and validates them once the probe block ends. */
    static final class Builder {
        String name;
        String displayName;
        String classes;
        String normalize = "raw";
        final List<MethodRule> methods = new ArrayList<>();
        String origin = "";
        /** Exact source locations of individual fields for line-accurate validation errors. */
        String classesOrigin = "";
        String normalizeOrigin = "";

        ProbeDefinition build() {
            if (name == null || name.isEmpty()) {
                throw new ProbeDefinitionException(origin,
                        "Missing 'name': a probe must have a name (used for configuration and UI display)");
            }
            if (classes == null || classes.isEmpty()) {
                throw new ProbeDefinitionException(origin,
                        "Probe '" + name + "' is missing 'classes': specify which classes to match");
            }
            ClassMatcher matcher;
            try {
                matcher = ClassMatcher.compile(classes);
            } catch (IllegalArgumentException e) {
                throw new ProbeDefinitionException(classesOrigin.isEmpty() ? origin : classesOrigin,
                        e.getMessage());
            }
            if (methods.isEmpty()) {
                throw new ProbeDefinitionException(origin,
                        "Probe '" + name + "' has no 'methods' entries: a probe without target methods does nothing");
            }
            return new ProbeDefinition(name, displayName == null || displayName.isEmpty()
                    ? name : displayName, matcher, payloadKindOf(), methods, origin);
        }

        private int payloadKindOf() {
            switch (normalize) {
                case "raw":
                    return ProbePayloadCache.KIND_RAW;
                case "sql":
                    return ProbePayloadCache.KIND_SQL;
                case "url":
                    return ProbePayloadCache.KIND_URL;
                case "redis":
                    return ProbePayloadCache.KIND_REDIS;
                default:
                    throw new ProbeDefinitionException(
                            normalizeOrigin.isEmpty() ? origin : normalizeOrigin,
                            "'normalize' must be one of raw, sql, url, or redis, got '" + normalize + "'");
            }
        }
    }
}
