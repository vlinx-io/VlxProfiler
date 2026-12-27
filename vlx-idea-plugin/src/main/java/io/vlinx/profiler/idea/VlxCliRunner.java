package io.vlinx.profiler.idea;

import com.intellij.execution.ExecutionException;
import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.execution.process.CapturingProcessHandler;
import com.intellij.execution.process.ProcessOutput;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Invokes the {@code vlx} CLI.
 *
 * <p><b>The plugin contains no profiling analysis logic of its own.</b> Hot Spots aggregation,
 * time attribution, and percentage denominators live entirely in {@code vlx-cli} and
 * {@code vlx-engine}. The plugin requests CSV output, parses it, and displays it in the table so
 * UI numbers always match CLI output.
 */
public final class VlxCliRunner {

    /** Command timeout in milliseconds; large snapshots can take over ten seconds, so allow two minutes. */
    private static final int TIMEOUT_MS = 120_000;

    private VlxCliRunner() {
    }

    /** Subprocess result: exit code, stdout, and stderr. */
    public record Result(int exitCode, @NotNull String stdout, @NotNull String stderr) {
        public boolean ok() {
            return exitCode == 0;
        }
    }

    /**
     * Runs a {@code vlx} subcommand.
     *
     * @param cliJar path to {@code vlx-cli.jar}
     * @param args   subcommand and arguments, e.g. {@code export}, {@code app.vlxsnap}, {@code --view}...
     */
    public static Result run(@NotNull Path cliJar, @NotNull List<String> args)
            throws ExecutionException {
        GeneralCommandLine command = new GeneralCommandLine();
        command.setExePath(VlxPaths.ideJava().toString());
        List<String> all = new ArrayList<>();
        all.add("-jar");
        all.add(cliJar.toString());
        all.addAll(args);
        command.addParameters(all);
        command.setCharset(StandardCharsets.UTF_8);
        ProcessOutput output = new CapturingProcessHandler(command).runProcess(TIMEOUT_MS, true);
        return new Result(output.getExitCode(), output.getStdout(), output.getStderr());
    }

    /**
     * Extracts CPU Hot Spots from a snapshot.
     *
     * <p>Uses CSV rather than the human-readable table because the formatted table truncates long
     * method names in the middle, which would break source navigation. CSV preserves full names.
     *
     * @throws ExecutionException if the command fails to launch or exits with a non-zero status
     */
    public static List<HotSpotRow> hotspots(@NotNull Project project, @NotNull Path snapshot,
                                            int limit) throws ExecutionException {
        Path cli = VlxPaths.cliJar(project);
        if (cli == null) {
            throw new ExecutionException(VlxPaths.missingMessage(project, "vlx-cli.jar"));
        }
        Result result = run(cli, List.of(
                VlxCommands.EXPORT, snapshot.toString(),
                "--view", "hotspots", "--format", "csv",
                "-n", String.valueOf(limit)));
        if (!result.ok()) {
            // Exit code 3 indicates the view has no data; the CLI explains why on stderr, so forward it verbatim.
            String detail = result.stderr().isBlank() ? result.stdout() : result.stderr();
            throw new ExecutionException("vlx export failed (exit code " + result.exitCode() + "): "
                    + detail.trim());
        }
        return parseHotspots(result.stdout());
    }

    /** Returns the snapshot summary lines produced by {@code vlx info}. */
    public static String info(@NotNull Project project, @NotNull Path snapshot)
            throws ExecutionException {
        Path cli = VlxPaths.cliJar(project);
        if (cli == null) {
            throw new ExecutionException(VlxPaths.missingMessage(project, "vlx-cli.jar"));
        }
        Result result = run(cli, List.of(VlxCommands.INFO, snapshot.toString()));
        return result.ok() ? result.stdout() : result.stderr();
    }

    /** Returns automated findings from {@code vlx diagnose} without re-implementing heuristics in the plugin. */
    public static String diagnose(@NotNull Project project, @NotNull Path snapshot)
            throws ExecutionException {
        Path cli = VlxPaths.cliJar(project);
        if (cli == null) {
            throw new ExecutionException(VlxPaths.missingMessage(project, "vlx-cli.jar"));
        }
        Result result = run(cli, List.of(VlxCommands.DIAGNOSE, snapshot.toString()));
        return result.ok() ? result.stdout() : result.stderr();
    }

    /**
     * Parses Hot Spots CSV according to RFC 4180.
     *
     * <p>Method labels frequently contain commas (generic signatures, inner classes), so naive
     * comma splitting is unsafe. This matches {@code CsvWriter}: unwrap quoted cells and unescape
     * doubled quotes.
     */
    static List<HotSpotRow> parseHotspots(@NotNull String csv) {
        List<HotSpotRow> rows = new ArrayList<>();
        boolean headerSkipped = false;
        for (List<String> cells : parseCsv(csv)) {
            if (!headerSkipped) {
                headerSkipped = true;
                continue;
            }
            if (cells.size() < 7) {
                continue;
            }
            try {
                rows.add(new HotSpotRow(
                        Integer.parseInt(cells.get(0).trim()),
                        cells.get(1),
                        Long.parseLong(cells.get(2).trim()),
                        Long.parseLong(cells.get(3).trim()),
                        Long.parseLong(cells.get(4).trim()),
                        Double.parseDouble(cells.get(5).trim())));
            } catch (NumberFormatException ignored) {
                // Skip malformed numeric rows rather than discarding the entire table.
            }
        }
        return rows;
    }

    private static List<List<String>> parseCsv(String csv) {
        List<List<String>> all = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        boolean started = false;
        for (int i = 0; i < csv.length(); i++) {
            char c = csv.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < csv.length() && csv.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(c);
                }
                continue;
            }
            if (c == '"' && cell.length() == 0) {
                quoted = true;
                started = true;
            } else if (c == ',') {
                row.add(cell.toString());
                cell.setLength(0);
                started = false;
            } else if (c == '\n') {
                row.add(cell.toString());
                cell.setLength(0);
                started = false;
                all.add(row);
                row = new ArrayList<>();
            } else if (c != '\r') {
                cell.append(c);
                started = true;
            }
        }
        if (started || cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            all.add(row);
        }
        return all;
    }
}
