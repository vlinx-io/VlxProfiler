package io.vlinx.profiler.idea;

import java.util.List;

/**
 * Authoritative inventory of {@code vlx} CLI subcommands invoked by this plugin.
 *
 * <p>Keeping all subcommand names in one place makes it straightforward to cross-check them
 * against {@code VlxCli.java} so renaming a CLI subcommand does not silently break the plugin
 * at runtime.
 */
public final class VlxCommands {

    /** Export Hot Spots as CSV for reliable parsing without column truncation. */
    public static final String EXPORT = "export";
    /** Snapshot overview: recorded views and sample counts. */
    public static final String INFO = "info";
    /** Automated diagnostics: lock contention, GC pressure, N+1 queries, thread pool starvation. */
    public static final String DIAGNOSE = "diagnose";

    /** Complete set of subcommands used by the plugin for verification. */
    public static final List<String> USED = List.of(EXPORT, INFO, DIAGNOSE);

    private VlxCommands() {
    }
}
