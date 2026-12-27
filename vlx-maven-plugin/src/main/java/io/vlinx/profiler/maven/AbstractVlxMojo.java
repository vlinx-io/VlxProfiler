package io.vlinx.profiler.maven;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;

import java.io.File;

/**
 * Parameters shared across all three goals: snapshot path, baseline path, and global skip flag.
 *
 * <p>Centralizing these parameters ensures that capture output, gate evaluation input, and
 * baseline saving always point to the exact same file paths instead of drifting out of sync.
 */
abstract class AbstractVlxMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    protected MavenProject project;

    /** Output file path for the snapshot captured during this build. */
    @Parameter(property = "vlx.snapshot",
            defaultValue = "${project.build.directory}/vlx/tests.vlxsnap")
    protected File snapshotFile;

    /**
     * Path to the baseline snapshot file.
     *
     * <p>Defaults to {@code .vlx/} under the project base directory so it is version-controlled
     * alongside the source code; keeping the baseline paired with the code ensures comparisons
     * stay aligned across revisions.
     */
    @Parameter(property = "vlx.baseline", defaultValue = "${project.basedir}/.vlx/baseline.vlxsnap")
    protected File baselineFile;

    /** Skips plugin execution entirely. Useful for temporarily disabling the gate in CI without editing {@code pom.xml}. */
    @Parameter(property = "vlx.skip", defaultValue = "false")
    protected boolean skip;
}
