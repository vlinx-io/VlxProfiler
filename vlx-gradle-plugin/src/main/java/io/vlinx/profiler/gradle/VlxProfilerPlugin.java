package io.vlinx.profiler.gradle;

import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.testing.Test;

import java.io.File;

/**
 * Gradle plugin entry point: attaches the profiler agent to test tasks and registers tasks
 * for regression checking and baseline updates.
 *
 * <pre>
 * plugins { id 'io.vlinx.profiler' }
 * </pre>
 *
 * <p>Registers two tasks:
 * <ul>
 *   <li>{@code vlxCheck} -- runs tests, compares the captured snapshot against the baseline,
 *       and fails the build on regressions. Attached to {@code check} by default so
 *       {@code gradle build} runs the gate automatically.</li>
 *   <li>{@code vlxSaveBaseline} -- saves the captured snapshot as the new baseline.</li>
 * </ul>
 */
public class VlxProfilerPlugin implements Plugin<Project> {

    @Override
    public void apply(Project project) {
        VlxProfilerExtension extension =
                project.getExtensions().create("vlxProfiler", VlxProfilerExtension.class);

        // Configure every Test task (e.g., test, integrationTest). Attaching only to the default
        // 'test' task would allow other test suites to run without the agent while leaving a stale
        // snapshot file on disk, silently masking missing coverage.
        project.getTasks().withType(Test.class).configureEach(test -> {
            test.getJvmArgumentProviders().add(new VlxAgentArgumentProvider(
                    extension, project.getProjectDir(), snapshotFile(project, extension)));
            // Force test re-execution if the snapshot file is missing.
            //
            // Gradle tracks source and classpath inputs on Test tasks, not the agent-written
            // snapshot file. If build/vlx is deleted and vlxCheck runs again, Gradle would
            // otherwise skip the tests as UP-TO-DATE, causing the gate to either fail with a
            // missing snapshot or compare against a stale snapshot.
            test.getOutputs().upToDateWhen(task -> !extension.isEnabled()
                    || snapshotFile(project, extension).isFile());
        });

        TaskProvider<VlxCheckTask> check =
                project.getTasks().register("vlxCheck", VlxCheckTask.class);
        TaskProvider<VlxSaveBaselineTask> saveBaseline =
                project.getTasks().register("vlxSaveBaseline", VlxSaveBaselineTask.class);
        check.configure(task -> task.dependsOn(project.getTasks().withType(Test.class)));
        saveBaseline.configure(task -> task.dependsOn(project.getTasks().withType(Test.class)));

        // Extension properties are finalized only after build.gradle evaluation completes,
        // so wire them into the tasks inside afterEvaluate.
        project.afterEvaluate(p -> {
            File snapshot = snapshotFile(p, extension);
            File baseline = baselineFile(p, extension);
            File report = reportFile(p, extension);
            check.configure(task -> {
                task.setSnapshotFile(snapshot);
                task.setBaselineFile(baseline);
                task.setReportFile(report);
                task.setDriftPercent(extension.getDriftPercent());
                task.setFailOnRegression(extension.isFailOnRegression());
                task.setFailOnMissingBaseline(extension.isFailOnMissingBaseline());
                task.setRules(extension.getRules());
            });
            saveBaseline.configure(task -> {
                task.setSnapshotFile(snapshot);
                task.setBaselineFile(baseline);
            });
            if (extension.isAttachToCheck()) {
                // The 'check' lifecycle task comes from the Java base plugin. If absent, skip
                // wiring silently; projects without it can still invoke vlxCheck directly.
                p.getTasks().matching(t -> "check".equals(t.getName()))
                        .configureEach(t -> t.dependsOn(check));
            }
        });
    }

    private static File snapshotFile(Project project, VlxProfilerExtension extension) {
        return extension.getSnapshotFile() != null ? extension.getSnapshotFile()
                : new File(project.getLayout().getBuildDirectory().get().getAsFile(),
                        "vlx/tests.vlxsnap");
    }

    private static File baselineFile(Project project, VlxProfilerExtension extension) {
        return extension.getBaselineFile() != null ? extension.getBaselineFile()
                : new File(project.getProjectDir(), ".vlx/baseline.vlxsnap");
    }

    private static File reportFile(Project project, VlxProfilerExtension extension) {
        return extension.getReportFile() != null ? extension.getReportFile()
                : new File(project.getLayout().getBuildDirectory().get().getAsFile(),
                        "vlx/gate-report.json");
    }
}
