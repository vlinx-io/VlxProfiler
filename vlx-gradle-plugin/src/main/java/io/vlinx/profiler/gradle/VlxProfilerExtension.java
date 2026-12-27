package io.vlinx.profiler.gradle;

import io.vlinx.profiler.gate.GateRule;
import org.gradle.api.Action;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * DSL extension backing the {@code vlxProfiler { ... }} block in {@code build.gradle}.
 *
 * <pre>
 * vlxProfiler {
 *     mode = 'instrument'
 *     instrumentFilter = 'profiled:com.example'
 *     driftPercent = 50
 *     rule {
 *         method = 'com.example.PriceEngine.revalue'
 *         metric = 'total'
 *     }
 * }
 * </pre>
 *
 * <p>Properties map one-to-one to the Maven plugin parameters and populate the same
 * {@code CaptureSpec} and {@code GateSpec}, ensuring identical snapshot capture and
 * regression verdicts regardless of which build tool runs the project.
 */
public class VlxProfilerExtension {

    private boolean enabled = true;
    private File agentPath;
    private File agentHome;
    private File javaAgentJar;
    private String mode = "sample";
    private String instrumentFilter;
    private String sampler;
    private String interval = "10ms";
    private boolean alloc;
    private boolean locks;
    private boolean telemetry;
    private boolean heap;
    private String probes;
    private String agentLogLevel = "warn";
    private String extraAgentOptions;
    private File snapshotFile;
    private File baselineFile;
    private File reportFile;
    private Double driftPercent;
    private boolean failOnRegression = true;
    private boolean failOnMissingBaseline = true;
    private boolean attachToCheck = true;
    private final List<GateRule> rules = new ArrayList<>();

    /** Adds a regression gate rule. */
    public void rule(Action<? super GateRule> action) {
        GateRule rule = new GateRule();
        action.execute(rule);
        rules.add(rule);
    }

    public List<GateRule> getRules() {
        return rules;
    }

    /** Whether to attach the profiler agent to test tasks. When {@code false}, only {@code vlxCheck} and {@code vlxSaveBaseline} are registered without modifying test execution. */
    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public File getAgentPath() {
        return agentPath;
    }

    /** Full path to the native profiler agent library. Auto-detected when omitted. */
    public void setAgentPath(File agentPath) {
        this.agentPath = agentPath;
    }

    public File getAgentHome() {
        return agentHome;
    }

    /** Path to the {@code dist} directory containing profiler agent artifacts. When omitted, resolved from environment variables or ancestor {@code dist/} directories. */
    public void setAgentHome(File agentHome) {
        this.agentHome = agentHome;
    }

    public File getJavaAgentJar() {
        return javaAgentJar;
    }

    public void setJavaAgentJar(File javaAgentJar) {
        this.javaAgentJar = javaAgentJar;
    }

    public String getMode() {
        return mode;
    }

    /** Profiling mode: {@code sample} or {@code instrument}. */
    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getInstrumentFilter() {
        return instrumentFilter;
    }

    /** Method filter scope for instrumentation (for example, {@code profiled:com.example}). Required in {@code instrument} mode. */
    public void setInstrumentFilter(String instrumentFilter) {
        this.instrumentFilter = instrumentFilter;
    }

    public String getSampler() {
        return sampler;
    }

    public void setSampler(String sampler) {
        this.sampler = sampler;
    }

    public String getInterval() {
        return interval;
    }

    public void setInterval(String interval) {
        this.interval = interval;
    }

    public boolean isAlloc() {
        return alloc;
    }

    public void setAlloc(boolean alloc) {
        this.alloc = alloc;
    }

    public boolean isLocks() {
        return locks;
    }

    public void setLocks(boolean locks) {
        this.locks = locks;
    }

    public boolean isTelemetry() {
        return telemetry;
    }

    public void setTelemetry(boolean telemetry) {
        this.telemetry = telemetry;
    }

    public boolean isHeap() {
        return heap;
    }

    public void setHeap(boolean heap) {
        this.heap = heap;
    }

    public String getProbes() {
        return probes;
    }

    /** Colon-separated list of probes to enable. */
    public void setProbes(String probes) {
        this.probes = probes;
    }

    public String getAgentLogLevel() {
        return agentLogLevel;
    }

    public void setAgentLogLevel(String agentLogLevel) {
        this.agentLogLevel = agentLogLevel;
    }

    public String getExtraAgentOptions() {
        return extraAgentOptions;
    }

    public void setExtraAgentOptions(String extraAgentOptions) {
        this.extraAgentOptions = extraAgentOptions;
    }

    public File getSnapshotFile() {
        return snapshotFile;
    }

    /** Output path for the captured snapshot. Defaults to {@code build/vlx/tests.vlxsnap}. */
    public void setSnapshotFile(File snapshotFile) {
        this.snapshotFile = snapshotFile;
    }

    public File getBaselineFile() {
        return baselineFile;
    }

    /** Path to the baseline snapshot. Defaults to {@code .vlx/baseline.vlxsnap}. */
    public void setBaselineFile(File baselineFile) {
        this.baselineFile = baselineFile;
    }

    public File getReportFile() {
        return reportFile;
    }

    public void setReportFile(File reportFile) {
        this.reportFile = reportFile;
    }

    public Double getDriftPercent() {
        return driftPercent;
    }

    /** Default maximum allowed regression drift above the baseline across all rules, in percent. No built-in default; see {@code GateSpec} for rationale. */
    public void setDriftPercent(Double driftPercent) {
        this.driftPercent = driftPercent;
    }

    public boolean isFailOnRegression() {
        return failOnRegression;
    }

    public void setFailOnRegression(boolean failOnRegression) {
        this.failOnRegression = failOnRegression;
    }

    public boolean isFailOnMissingBaseline() {
        return failOnMissingBaseline;
    }

    public void setFailOnMissingBaseline(boolean failOnMissingBaseline) {
        this.failOnMissingBaseline = failOnMissingBaseline;
    }

    public boolean isAttachToCheck() {
        return attachToCheck;
    }

    /** Whether to wire {@code vlxCheck} as a dependency of {@code check} so {@code gradle build} enforces the gate. Enabled by default. */
    public void setAttachToCheck(boolean attachToCheck) {
        this.attachToCheck = attachToCheck;
    }
}
