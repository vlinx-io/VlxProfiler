package io.vlinx.profiler.probe.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method as a custom probe point for the profiler.
 *
 * <p>External probe configuration targets third-party frameworks whose source code cannot be
 * modified, whereas {@code @VlxProbe} captures domain-specific business dimensions -- such as
 * tenant, job type, or channel -- known only to application code.
 *
 * <pre>
 * &#64;VlxProbe(name = "batchjob", split = true, payload = "jobName")
 * public void run(String jobName) { ... }
 * </pre>
 *
 * <p><b>This JAR is not required on the runtime classpath.</b> Its retention policy is
 * {@link RetentionPolicy#CLASS}: the compiler writes the annotation into class-file bytecode,
 * and the JVM ignores it at load time while the profiler agent reads it directly from bytecode.
 * Reference this artifact at compile time only (for example with {@code <scope>provided</scope>}
 * in Maven) without adding a production runtime dependency.
 *
 * <p>When no profiler agent is attached, the annotation has zero runtime effect.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface VlxProbe {

    /**
     * Logical probe name. Methods sharing the same probe name are aggregated under a single
     * probe entry in the UI.
     *
     * <p>Defaults to the simple name of the declaring class when omitted.
     */
    String name() default "";

    /** Display label in the UI; defaults to {@link #name()} when empty. */
    String displayName() default "";

    /**
     * Uses this method execution as a split context so downstream probe events recorded while
     * it is on the call stack are attributed under its payload (for example, breaking down
     * downstream activity by tenant or batch job type).
     */
    boolean split() default false;

    /**
     * Parameter used as the probe payload string, specified by parameter name (e.g. {@code "jobName"}).
     *
     * <p>Resolving parameter names requires compilation with {@code -parameters}; otherwise
     * positional syntax ({@code "arg0"}, {@code "arg1"}, ...) can be used instead, which the
     * agent reports at startup.
     *
     * <p>The selected parameter must be of type {@link String}. When omitted, only invocation
     * count and duration are recorded.
     */
    String payload() default "";
}
