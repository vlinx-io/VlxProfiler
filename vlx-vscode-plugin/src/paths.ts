import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';

/**
 * Locates vlx distribution artifacts (native agent library and JARs).
 *
 * Search order matches `AgentFiles` on the Java side: explicit `vlx.distDir` setting,
 * `VLX_AGENT_HOME` environment variable, and `dist/` directories walking up from the workspace
 * root. Keeping the Maven plugin, IntelliJ plugin, and VS Code extension aligned prevents
 * discrepancies where the CLI finds the agent but an IDE plugin does not.
 */

/** Maximum parent directory levels to walk upward when searching for `dist/`. */
const MAX_PARENTS = 6;

/** Native agent library filenames across supported platforms. */
const LIBRARY_NAMES = ['libvlxagent.dylib', 'libvlxagent.so', 'vlxagent.dll'];

export function workspaceDir(): string {
    const folders = vscode.workspace.workspaceFolders;
    return folders && folders.length > 0 ? folders[0].uri.fsPath : process.cwd();
}

/** Returns all candidate directories searched, so missing-file errors can report them clearly. */
export function searchDirs(): string[] {
    const dirs: string[] = [];
    const configured = vscode.workspace.getConfiguration('vlx').get<string>('distDir', '').trim();
    if (configured) {
        dirs.push(configured);
    }
    const fromEnv = process.env.VLX_AGENT_HOME;
    if (fromEnv) {
        dirs.push(fromEnv);
    }
    let dir = workspaceDir();
    for (let i = 0; i <= MAX_PARENTS; i++) {
        dirs.push(path.join(dir, 'dist'));
        const parent = path.dirname(dir);
        if (parent === dir) {
            break;
        }
        dir = parent;
    }
    return dirs;
}

function findInDirs(names: string[]): string | undefined {
    for (const dir of searchDirs()) {
        for (const name of names) {
            const candidate = path.join(dir, name);
            if (fs.existsSync(candidate) && fs.statSync(candidate).isFile()) {
                return candidate;
            }
        }
    }
    return undefined;
}

/** Resolves the native agent shared library path. */
export function agentLibrary(): string | undefined {
    const fromEnv = process.env.VLX_AGENT_PATH;
    if (fromEnv && fs.existsSync(fromEnv)) {
        return fromEnv;
    }
    return findInDirs(LIBRARY_NAMES);
}

/** Resolves the Java-side `vlx-agent.jar` path (not needed for pure sampling). */
export function javaAgentJar(): string | undefined {
    const fromEnv = process.env.VLX_AGENT_JAR;
    if (fromEnv && fs.existsSync(fromEnv)) {
        return fromEnv;
    }
    return findInDirs(['vlx-agent.jar']);
}

/** Resolves `vlx-cli.jar` used to compute Hot Spots, summary info, and diagnostics. */
export function cliJar(): string | undefined {
    return findInDirs(['vlx-cli.jar']);
}

/** Resolves `vlx-server.jar` used to view snapshots in a browser. */
export function serverJar(): string | undefined {
    return findInDirs(['vlx-server.jar']);
}

/** Resolves the `java` executable used to launch `vlx-cli.jar` and `vlx-server.jar`. */
export function javaExecutable(): string {
    const configured = vscode.workspace.getConfiguration('vlx')
        .get<string>('javaExecutable', '').trim();
    if (configured) {
        return configured;
    }
    const home = process.env.JAVA_HOME;
    if (home) {
        const candidate = path.join(home, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
        if (fs.existsSync(candidate)) {
            return candidate;
        }
    }
    return 'java';
}

/** Formats an actionable error message when a required vlx artifact cannot be found. */
export function missingMessage(what: string): string {
    return [
        `Could not find ${what}. Searched directories:`,
        ...searchDirs().map((d) => `  ${d}`),
        'Set vlx.distDir in settings to the dist directory containing it, or set VLX_AGENT_HOME.',
    ].join('\n');
}

/** Computes the output snapshot path under `<workspace>/.vlx/`, named after the launch configuration. */
export function snapshotFor(configurationName: string): string {
    const safe = configurationName.replace(/[^A-Za-z0-9._-]/g, '_') || 'launch';
    return path.join(workspaceDir(), '.vlx', `${safe}.vlxsnap`);
}
