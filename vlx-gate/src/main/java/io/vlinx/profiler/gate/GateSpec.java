package io.vlinx.profiler.gate;

import java.util.ArrayList;
import java.util.List;

/**
 * Complete gate evaluation configuration: rules to enforce and optional default drift tolerance.
 *
 * <p>Populated from {@code pom.xml} in Maven or {@code build.gradle} in Gradle so both build
 * plugins share identical evaluation semantics.
 */
public final class GateSpec {

    private final List<GateRule> rules = new ArrayList<>();
    private Double driftPercent;

    public GateSpec addRule(GateRule rule) {
        rules.add(rule);
        return this;
    }

    public GateSpec rules(List<GateRule> value) {
        rules.clear();
        if (value != null) {
            rules.addAll(value);
        }
        return this;
    }

    /**
     * Default allowed drift percentage across all rules unless overridden on an individual rule.
     *
     * <p>Intentionally has no built-in default: acceptable noise depends on the host machine and
     * workload, so users should calibrate it by running several unchanged builds and choosing a
     * percentage comfortably above the observed variance rather than relying on an arbitrary 10%.
     */
    public GateSpec driftPercent(Double value) {
        this.driftPercent = value;
        return this;
    }

    public List<GateRule> rules() {
        return List.copyOf(rules);
    }

    public Double driftPercent() {
        return driftPercent;
    }
}
