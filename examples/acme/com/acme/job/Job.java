package com.acme.job;

/**
 * Base class for a batch job.
 *
 * <p>Used as a <b>splitting</b> boundary: every RPC issued while a job executes is attributed to
 * that job. Splitting by business job type illustrates what custom probes add beyond built-in
 * probes, since only the application defines these domain boundaries.
 *
 * <p>{@code run()} is abstract so each concrete subclass implements its own entry point. Matching
 * {@code com.acme.job.*Job} therefore instruments each subclass's {@code run()} individually rather
 * than collapsing all jobs onto a single base-class method.
 */
public abstract class Job {

    private final String jobName;
    private long runs;

    protected Job(String jobName) {
        this.jobName = jobName;
    }

    /** Target getter for the {@code this.getJobName()} extraction chain. */
    public String getJobName() {
        return jobName;
    }

    public long runs() {
        return runs;
    }

    protected void countRun() {
        runs++;
    }

    /** Entry point intercepted by the custom probe. */
    public abstract void run();
}
