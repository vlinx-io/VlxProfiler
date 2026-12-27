import { execFile } from 'child_process';
import { cliJar, javaExecutable, missingMessage } from './paths';

/**
 * Invokes the `vlx` CLI.
 *
 * This extension intentionally contains zero profiling analysis logic. Hot Spots aggregation,
 * self/total time attribution, and percentage denominators all live in `vlx-cli` and `vlx-engine`.
 * The extension simply requests CSV output and renders it in the tree view, ensuring editor
 * numbers always match the CLI.
 */

/**
 * List of `vlx` CLI subcommands invoked by this extension.
 * Kept in sync with the command dispatch table in `VlxCli.java`.
 */
export const USED_CLI_COMMANDS = ['export', 'info', 'diagnose'];

/** Command timeout in milliseconds; large snapshots can take over ten seconds to analyze. */
const TIMEOUT_MS = 120_000;

export interface CliResult {
    code: number;
    stdout: string;
    stderr: string;
}

export function runCli(args: string[]): Promise<CliResult> {
    const jar = cliJar();
    if (!jar) {
        return Promise.reject(new Error(missingMessage('vlx-cli.jar')));
    }
    return new Promise((resolve, reject) => {
        execFile(
            javaExecutable(),
            ['-jar', jar, ...args],
            { timeout: TIMEOUT_MS, maxBuffer: 64 * 1024 * 1024, encoding: 'utf8' },
            (error, stdout, stderr) => {
                if (error && typeof (error as NodeJS.ErrnoException).code === 'string') {
                    // Distinguish spawn failures (e.g., missing java or EACCES) from non-zero
                    // process exit codes: propagate spawn errors directly and return exit codes
                    // for callers to inspect.
                    reject(error);
                    return;
                }
                const code = error && typeof error.code === 'number' ? error.code : 0;
                resolve({ code, stdout, stderr });
            },
        );
    });
}

export interface HotSpotRow {
    rank: number;
    /** Formatted method name, e.g. `com.example.Foo.bar()`. */
    method: string;
    selfNanos: number;
    totalNanos: number;
    samples: number;
    selfPercent: number;
}

/**
 * Loads CPU Hot Spots from a snapshot.
 *
 * Requests CSV rather than a human-formatted table because table output truncates long method
 * names in the middle, which breaks source navigation. CSV preserves full method names.
 */
export async function hotspots(snapshot: string, limit: number): Promise<HotSpotRow[]> {
    const result = await runCli([
        'export', snapshot, '--view', 'hotspots', '--format', 'csv', '-n', String(limit),
    ]);
    if (result.code !== 0) {
        const detail = (result.stderr || result.stdout).trim();
        throw new Error(`vlx export failed (exit code ${result.code}): ${detail}`);
    }
    return parseHotspots(result.stdout);
}

/** Returns the snapshot summary printed by `vlx info`. */
export async function info(snapshot: string): Promise<string> {
    const result = await runCli(['info', snapshot]);
    return result.code === 0 ? result.stdout : result.stderr;
}

/** Returns diagnostic findings printed by `vlx diagnose`. */
export async function diagnose(snapshot: string): Promise<string> {
    const result = await runCli(['diagnose', snapshot]);
    return result.code === 0 ? result.stdout : result.stderr;
}

/**
 * Parses Hot Spots CSV output according to RFC 4180.
 *
 * Method signatures frequently contain commas (generic parameters, inner classes), so naive
 * comma splitting is unsafe. This parser mirrors Java's `CsvWriter`: quoted fields are unquoted
 * and escaped `""` pairs are unescaped to `"`.
 */
export function parseHotspots(csv: string): HotSpotRow[] {
    const rows: HotSpotRow[] = [];
    const table = parseCsv(csv);
    for (let i = 1; i < table.length; i++) {
        const cells = table[i];
        if (cells.length < 7) {
            continue;
        }
        const rank = Number(cells[0]);
        const selfNanos = Number(cells[2]);
        const totalNanos = Number(cells[3]);
        const samples = Number(cells[4]);
        const selfPercent = Number(cells[5]);
        if (!Number.isFinite(rank) || !Number.isFinite(selfNanos)) {
            continue;
        }
        rows.push({ rank, method: cells[1], selfNanos, totalNanos, samples, selfPercent });
    }
    return rows;
}

function parseCsv(csv: string): string[][] {
    const all: string[][] = [];
    let row: string[] = [];
    let cell = '';
    let quoted = false;
    let started = false;
    for (let i = 0; i < csv.length; i++) {
        const c = csv[i];
        if (quoted) {
            if (c === '"') {
                if (csv[i + 1] === '"') {
                    cell += '"';
                    i++;
                } else {
                    quoted = false;
                }
            } else {
                cell += c;
            }
            continue;
        }
        if (c === '"' && cell.length === 0) {
            quoted = true;
            started = true;
        } else if (c === ',') {
            row.push(cell);
            cell = '';
            started = false;
        } else if (c === '\n') {
            row.push(cell);
            cell = '';
            started = false;
            all.push(row);
            row = [];
        } else if (c !== '\r') {
            cell += c;
            started = true;
        }
    }
    if (started || cell.length > 0 || row.length > 0) {
        row.push(cell);
        all.push(row);
    }
    return all;
}

/** Formats nanoseconds into a human-readable duration string. */
export function humanNanos(nanos: number): string {
    if (nanos < 1000) {
        return `${nanos} ns`;
    }
    if (nanos < 1_000_000) {
        return `${(nanos / 1000).toFixed(1)} µs`;
    }
    if (nanos < 1_000_000_000) {
        return `${(nanos / 1_000_000).toFixed(1)} ms`;
    }
    return `${(nanos / 1_000_000_000).toFixed(2)} s`;
}
