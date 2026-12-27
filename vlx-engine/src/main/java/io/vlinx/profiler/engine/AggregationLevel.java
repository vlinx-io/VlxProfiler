package io.vlinx.profiler.engine;

/**
 * Granularity at which a Call Tree aggregates frames.
 *
 * <p>Changing the aggregation level offers different views over the same samples: method-level
 * pinpoints slow code paths, class-level shows the overall cost of a component, and package-level
 * separates application code from framework overhead. The level only determines which frames merge
 * into the same node; time accounting rules remain identical.
 */
public enum AggregationLevel {
    /** Aggregate by method; node key is the method ID. */
    METHOD,
    /** Aggregate by class; node key is the class name index in the string pool. */
    CLASS,
    /** Aggregate by package; node key is an engine-assigned dense package index. */
    PACKAGE
}
