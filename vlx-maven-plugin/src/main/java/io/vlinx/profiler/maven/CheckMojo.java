package io.vlinx.profiler.maven;

import io.vlinx.profiler.gate.Gate;
import io.vlinx.profiler.gate.GateReport;
import io.vlinx.profiler.gate.GateRule;
import io.vlinx.profiler.gate.GateSpec;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Compares the captured snapshot against the baseline and fails the build on regressions.
 *
 * <p>All comparison logic -- method matching, probe aggregation by payload description, and
 * telemetry summarization -- delegates directly to the analysis engine's comparison classes,
 * identical to {@code vlx compare} and the UI comparison view. This goal evaluates those deltas
 * against configured thresholds and translates the result into a Maven build pass or failure.
 */
@Mojo(name = "check", defaultPhase = LifecyclePhase.VERIFY, threadSafe = true)
public class CheckMojo extends AbstractVlxMojo {

    /**
     * Regression gate rules to evaluate (one metric per rule; see the README for syntax).
     *
     * <pre>
     * &lt;rules&gt;
     *   &lt;rule&gt;
     *     &lt;method&gt;com.example.PriceEngine.revalue&lt;/method&gt;
     *     &lt;metric&gt;total&lt;/metric&gt;
     *     &lt;driftPercent&gt;50&lt;/driftPercent&gt;
     *   &lt;/rule&gt;
     * &lt;/rules&gt;
     * </pre>
     */
    @Parameter
    private List<GateRule> rules = new ArrayList<>();

    /**
     * Default maximum allowed regression drift above the baseline across all rules, in percent.
     * Overridden by a rule's own {@code driftPercent} when specified.
     *
     * <p>No built-in default is provided; determine an appropriate threshold empirically by
     * running several consecutive builds without code changes, observing the maximum run-to-run
     * variance, and picking a value comfortably above that noise floor.
     */
    @Parameter(property = "vlx.driftPercent")
    private Double driftPercent;

    /** Output file for the JSON gate report, useful for CI trend tracking and automated scripts without parsing build logs. */
    @Parameter(property = "vlx.report",
            defaultValue = "${project.build.directory}/vlx/gate-report.json")
    private File reportFile;

    /** Whether to fail the Maven build when regressions are detected. When {@code false}, violations are reported without failing the build. */
    @Parameter(property = "vlx.failOnRegression", defaultValue = "true")
    private boolean failOnRegression;

    /**
     * Whether to fail the build when the baseline snapshot file does not exist.
     *
     * <p>Enabled by default so a missing or accidentally deleted baseline cannot silently pass
     * CI while leaving the regression gate inactive.
     */
    @Parameter(property = "vlx.failOnMissingBaseline", defaultValue = "true")
    private boolean failOnMissingBaseline;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (skip) {
            getLog().info("vlx: skipping regression check (vlx.skip=true)");
            return;
        }
        if (rules.isEmpty()) {
            throw new MojoExecutionException(
                    "No regression gate rules configured. Add at least one <rule> under <rules> in the check goal "
                            + "specifying a method, probe/SQL target, or telemetry channel to monitor.");
        }
        if (!snapshotFile.isFile()) {
            throw new MojoExecutionException("Captured snapshot not found: " + snapshotFile
                    + ". Verify that vlx:prepare-agent executed and that Surefire's argLine "
                    + "was not overwritten by another configuration.");
        }
        if (!baselineFile.isFile()) {
            String message = "Baseline snapshot not found: " + baselineFile
                    + ". On initial setup, run 'mvn vlx:save-baseline' on a clean build to record a baseline "
                    + "and commit it to version control alongside your code.";
            if (failOnMissingBaseline) {
                throw new MojoExecutionException(message);
            }
            getLog().warn("vlx: " + message);
            return;
        }

        GateSpec spec = new GateSpec().rules(rules).driftPercent(driftPercent);
        GateReport report;
        try {
            report = Gate.run(baselineFile.toPath(), snapshotFile.toPath(), spec);
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to read snapshot: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }

        for (String line : report.toText().split("\n")) {
            getLog().info(line);
        }
        writeReport(report);

        if (!report.passed() && failOnRegression) {
            throw new MojoFailureException("Performance regression gate failed with " + report.blockingCount()
                    + " blocking rule violation(s). See output above and " + reportFile);
        }
    }

    private void writeReport(GateReport report) throws MojoExecutionException {
        if (reportFile == null) {
            return;
        }
        try {
            File parent = reportFile.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            Files.writeString(reportFile.toPath(), report.toJson(), StandardCharsets.UTF_8);
            getLog().info("vlx: gate report written to " + reportFile);
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to write gate report: " + e.getMessage(), e);
        }
    }
}
