package io.vlinx.profiler.gradle;

import io.vlinx.profiler.gate.Gate;
import io.vlinx.profiler.gate.GateReport;
import io.vlinx.profiler.gate.GateRule;
import io.vlinx.profiler.gate.GateSpec;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.tasks.TaskAction;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Compares the captured test snapshot against the baseline and fails the build on regressions.
 *
 * <p>Equivalent to {@code vlx:check} in the Maven plugin and backed by the same {@link Gate}.
 */
public class VlxCheckTask extends DefaultTask {

    private File snapshotFile;
    private File baselineFile;
    private File reportFile;
    private Double driftPercent;
    private boolean failOnRegression = true;
    private boolean failOnMissingBaseline = true;
    private List<GateRule> rules = new ArrayList<>();

    public VlxCheckTask() {
        setGroup("verification");
        setDescription("Compares the captured test snapshot against the baseline and fails the build on performance regressions");
        // Always execute. Because the input is a freshly captured snapshot whose contents vary
        // across runs, Gradle's up-to-date skipping would bypass the regression gate.
        getOutputs().upToDateWhen(task -> false);
    }

    @TaskAction
    public void check() {
        if (rules.isEmpty()) {
            throw new GradleException(
                    "No regression gate rules configured. Add at least one rule { } block under vlxProfiler "
                            + "specifying a method, probe/SQL target, or telemetry channel to monitor.");
        }
        if (snapshotFile == null || !snapshotFile.isFile()) {
            throw new GradleException("Captured snapshot not found: " + snapshotFile
                    + ". Verify that the test task actually ran and that vlxProfiler.enabled is not set to false.");
        }
        if (baselineFile == null || !baselineFile.isFile()) {
            String message = "Baseline snapshot not found: " + baselineFile
                    + ". On initial setup, run 'gradle vlxSaveBaseline' on a clean build to record a baseline "
                    + "and commit it to version control alongside your code.";
            if (failOnMissingBaseline) {
                throw new GradleException(message);
            }
            getLogger().warn("vlx: {}", message);
            return;
        }

        GateSpec spec = new GateSpec().rules(rules).driftPercent(driftPercent);
        GateReport report;
        try {
            report = Gate.run(baselineFile.toPath(), snapshotFile.toPath(), spec);
        } catch (IOException e) {
            throw new GradleException("Failed to read snapshot: " + e.getMessage(), e);
        }

        for (String line : report.toText().split("\n")) {
            getLogger().lifecycle(line);
        }
        writeReport(report);

        if (!report.passed() && failOnRegression) {
            throw new GradleException("Performance regression gate failed with " + report.blockingCount()
                    + " blocking rule violation(s). See output above and " + reportFile);
        }
    }

    private void writeReport(GateReport report) {
        if (reportFile == null) {
            return;
        }
        try {
            File parent = reportFile.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            Files.writeString(reportFile.toPath(), report.toJson(), StandardCharsets.UTF_8);
            getLogger().lifecycle("vlx: gate report written to " + reportFile);
        } catch (IOException e) {
            throw new GradleException("Failed to write gate report: " + e.getMessage(), e);
        }
    }

    public void setSnapshotFile(File snapshotFile) {
        this.snapshotFile = snapshotFile;
    }

    public void setBaselineFile(File baselineFile) {
        this.baselineFile = baselineFile;
    }

    public void setReportFile(File reportFile) {
        this.reportFile = reportFile;
    }

    public void setDriftPercent(Double driftPercent) {
        this.driftPercent = driftPercent;
    }

    public void setFailOnRegression(boolean failOnRegression) {
        this.failOnRegression = failOnRegression;
    }

    public void setFailOnMissingBaseline(boolean failOnMissingBaseline) {
        this.failOnMissingBaseline = failOnMissingBaseline;
    }

    public void setRules(List<GateRule> rules) {
        this.rules = new ArrayList<>(rules);
    }
}
