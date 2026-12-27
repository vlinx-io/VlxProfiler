package io.vlinx.profiler.gate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Capture specification for a profiled test run: sampling vs. instrumentation, enabled collectors,
 * and snapshot output path.
 *
 * <p>This class translates build configuration into JVM arguments ({@code -agentpath:} and
 * {@code -javaagent:}); actual profiling is performed by the agent. Both the Maven and Gradle
 * plugins populate this class from {@code pom.xml} or {@code build.gradle}, guaranteeing identical
 * argument construction across build tools.
 *
 * <p>Option names and values match {@code vlx attach} (see {@code vlx-agent-native/src/options.cpp}).
 *
 * <p>{@code duration=} is intentionally omitted: test runs decide their own lifetime, and omitting
 * {@code duration=} tells the agent to flush the snapshot on {@code VMDeath} when the test JVM exits.
 */
public final class CaptureSpec {

    /** Pure sampling without bytecode instrumentation. Fixed overhead, estimated call counts. */
    public static final String MODE_SAMPLE = "sample";
    /** Bytecode instrumentation at method entry/exit. Exact invocation counts at tens of nanoseconds per call. */
    public static final String MODE_INSTRUMENT = "instrument";

    private Path agentLibrary;
    private Path javaAgentJar;
    private Path output;
    private String mode = MODE_SAMPLE;
    private String instrumentFilter;
    private String sampler;
    private String interval = "10ms";
    private boolean cpu = true;
    private boolean alloc;
    private boolean locks;
    private boolean telemetry;
    private boolean heap;
    private String probes = "";
    private String agentLogLevel = "warn";
    private String extraAgentOptions = "";

    public CaptureSpec agentLibrary(Path value) {
        this.agentLibrary = value;
        return this;
    }

    public CaptureSpec javaAgentJar(Path value) {
        this.javaAgentJar = value;
        return this;
    }

    public CaptureSpec output(Path value) {
        this.output = value;
        return this;
    }

    /** {@code sample} or {@code instrument}; any other value fails immediately. */
    public CaptureSpec mode(String value) {
        String m = value == null ? MODE_SAMPLE : value.trim().toLowerCase(Locale.ROOT);
        if (!MODE_SAMPLE.equals(m) && !MODE_INSTRUMENT.equals(m)) {
            throw new IllegalArgumentException(
                    "Capture mode must be 'sample' or 'instrument', got: " + value);
        }
        this.mode = m;
        return this;
    }

    public CaptureSpec instrumentFilter(String value) {
        this.instrumentFilter = value;
        return this;
    }

    public CaptureSpec sampler(String value) {
        this.sampler = value;
        return this;
    }

    public CaptureSpec interval(String value) {
        this.interval = value;
        return this;
    }

    public CaptureSpec cpu(boolean value) {
        this.cpu = value;
        return this;
    }

    public CaptureSpec alloc(boolean value) {
        this.alloc = value;
        return this;
    }

    public CaptureSpec locks(boolean value) {
        this.locks = value;
        return this;
    }

    public CaptureSpec telemetry(boolean value) {
        this.telemetry = value;
        return this;
    }

    public CaptureSpec heap(boolean value) {
        this.heap = value;
        return this;
    }

    /** Colon-separated probe names to enable, such as {@code jdbc:http}. An empty string disables all probes. */
    public CaptureSpec probes(String value) {
        this.probes = value == null ? "" : value.trim();
        return this;
    }

    public CaptureSpec agentLogLevel(String value) {
        this.agentLogLevel = value == null || value.isEmpty() ? "warn" : value.trim();
        return this;
    }

    /** Raw options appended verbatim to {@code -agentpath:} for agent flags not exposed directly here. */
    public CaptureSpec extraAgentOptions(String value) {
        this.extraAgentOptions = value == null ? "" : value.trim();
        return this;
    }

    public String mode() {
        return mode;
    }

    public Path output() {
        return output;
    }

    /** Whether {@code vlx-agent.jar} is required (needed for bytecode instrumentation and probes). */
    public boolean needsJavaAgent() {
        return MODE_INSTRUMENT.equals(mode) || !probes.isEmpty();
    }

    /** Option string placed after {@code =} in {@code -agentpath:}. */
    public String agentOptionString() {
        requireOutput();
        List<String> options = new ArrayList<>();
        options.add("output=" + output.toAbsolutePath());
        // Lower log verbosity on both the native and Java sides; suppressing only Java logs would
        // still print native capture config and shutdown stats into the middle of test stderr.
        options.add("log=" + agentLogLevel);
        options.add("cpu=" + cpu);
        options.add("sampler=" + (sampler == null || sampler.isEmpty()
                ? AgentFiles.defaultSampler() : sampler));
        options.add("interval=" + interval);
        if (alloc) {
            options.add("alloc=true");
        }
        if (locks) {
            options.add("locks=true");
        }
        if (telemetry) {
            options.add("telemetry=true");
        }
        if (heap) {
            options.add("heap=true");
        }
        if (MODE_INSTRUMENT.equals(mode)) {
            if (instrumentFilter == null || instrumentFilter.isBlank()) {
                throw new IllegalStateException(
                        "Instrumentation mode requires instrumentFilter to specify which classes to instrument. "
                                + "Without a filter, the JDK and all frameworks would be instrumented, "
                                + "slowing the target JVM to a crawl. "
                                + "Example allowlist: profiled:com.example");
            }
            options.add("mode=instrument");
            options.add("instrfilter=" + instrumentFilter.trim());
        }
        if (!extraAgentOptions.isEmpty()) {
            options.add(extraAgentOptions);
        }
        return String.join(",", options);
    }

    /** Option string placed after {@code =} in {@code -javaagent:}, or empty when the Java agent is not needed. */
    public String javaAgentOptionString() {
        if (!needsJavaAgent()) {
            return "";
        }
        // Explicitly disable all probes when none are requested. Omitting probes= enables all 13
        // built-in probes by default, adding unnecessary overhead in instrumentation mode and
        // mixing unsolicited probe events into the snapshot. "none" matches no probe name.
        return "log=" + agentLogLevel + ",probes=" + (probes.isEmpty() ? "none" : probes);
    }

    /**
     * JVM arguments to pass to the test process. Order matters: {@code -agentpath} must come first
     * so the native runtime is initialized before {@code -javaagent} instrumentation hooks run.
     */
    public List<String> jvmArguments() {
        if (agentLibrary == null) {
            throw new IllegalStateException("Native agent shared library not found");
        }
        List<String> args = new ArrayList<>(2);
        args.add(quoteIfNeeded("-agentpath:" + agentLibrary.toAbsolutePath()
                + "=" + agentOptionString()));
        if (needsJavaAgent()) {
            if (javaAgentJar == null) {
                throw new IllegalStateException(
                        (MODE_INSTRUMENT.equals(mode) ? "Instrumentation mode requires" : "Probes require")
                                + " vlx-agent.jar for bytecode transformation, but the file was not found");
            }
            args.add(quoteIfNeeded("-javaagent:" + javaAgentJar.toAbsolutePath()
                    + "=" + javaAgentOptionString()));
        }
        return args;
    }

    /**
     * Quotes arguments containing spaces.
     *
     * <p>Surefire splits {@code argLine} on whitespace, so an unquoted path with spaces gets split
     * in half and fails with a misleading library-not-found error.
     */
    private static String quoteIfNeeded(String arg) {
        return arg.indexOf(' ') < 0 ? arg : "\"" + arg + "\"";
    }

    private void requireOutput() {
        if (output == null) {
            throw new IllegalStateException("Snapshot output path is not configured");
        }
    }
}
