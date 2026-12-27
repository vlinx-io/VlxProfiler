package io.vlinx.profiler.maven;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Mojo;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Saves the captured snapshot as the baseline for future regression comparisons.
 *
 * <p>Intentionally unbound from any default Maven lifecycle phase: updating the baseline is an
 * explicit human confirmation that current performance is acceptable. Saving automatically on
 * every build would let gradual day-by-day regressions compound unnoticed without ever failing
 * the gate.
 *
 * <pre>
 *   mvn test vlx:save-baseline
 * </pre>
 */
@Mojo(name = "save-baseline", threadSafe = true)
public class SaveBaselineMojo extends AbstractVlxMojo {

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            getLog().info("vlx: skipping baseline save (vlx.skip=true)");
            return;
        }
        if (!snapshotFile.isFile()) {
            throw new MojoExecutionException("Captured snapshot not found: " + snapshotFile
                    + ". Run tests with vlx:prepare-agent first before saving the baseline.");
        }
        try {
            File parent = baselineFile.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            Files.copy(snapshotFile.toPath(), baselineFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to save baseline: " + e.getMessage(), e);
        }
        getLog().info("vlx: baseline saved to " + baselineFile + ". "
                + "Commit it to version control alongside your code for future builds.");
    }
}
