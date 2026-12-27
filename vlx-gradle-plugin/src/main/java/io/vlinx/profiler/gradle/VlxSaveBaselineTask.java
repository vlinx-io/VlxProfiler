package io.vlinx.profiler.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.tasks.TaskAction;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Saves the captured snapshot as the baseline for future regression comparisons.
 *
 * <p>Only runs when invoked explicitly. Updating the baseline automatically on every build
 * would allow gradual day-by-day regressions to compound unnoticed without ever failing the gate.
 */
public class VlxSaveBaselineTask extends DefaultTask {

    private File snapshotFile;
    private File baselineFile;

    public VlxSaveBaselineTask() {
        setGroup("verification");
        setDescription("Saves the captured test snapshot as the performance baseline");
        getOutputs().upToDateWhen(task -> false);
    }

    @TaskAction
    public void save() {
        if (snapshotFile == null || !snapshotFile.isFile()) {
            throw new GradleException("Captured snapshot not found: " + snapshotFile
                    + ". Run the tests first before saving the baseline.");
        }
        try {
            File parent = baselineFile.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            Files.copy(snapshotFile.toPath(), baselineFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new GradleException("Failed to save baseline: " + e.getMessage(), e);
        }
        getLogger().lifecycle("vlx: baseline saved to " + baselineFile
                + ". Commit it to version control alongside your code for future builds.");
    }

    public void setSnapshotFile(File snapshotFile) {
        this.snapshotFile = snapshotFile;
    }

    public void setBaselineFile(File baselineFile) {
        this.baselineFile = baselineFile;
    }
}
