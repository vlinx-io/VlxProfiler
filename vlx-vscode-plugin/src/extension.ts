import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import { optionsFromSettings, vmArgs } from './agent';
import { HotSpotRow } from './cli';
import { HotspotsProvider } from './hotspotsView';
import { jumpTo } from './navigate';
import { agentLibrary, missingMessage, snapshotFor, workspaceDir } from './paths';
import { openInBrowser, shutdown } from './server';

/**
 * Extension entry point.
 *
 * Responsibilities: attach the vlx agent to a Java launch configuration, display Hot Spots in the
 * sidebar, and jump from any Hot Spot row to its source declaration. All snapshot analysis is
 * delegated to `vlx-cli` and `vlx-server`.
 */

/** Whether to attach the agent on the next Java launch. Armed once per command invocation and cleared on use. */
let armed = false;

/** Snapshot output path for the active armed launch, picked up once the debug session terminates. */
let pendingSnapshot: string | undefined;

let hotspots: HotspotsProvider;

/**
 * Extension API exposed for automated integration tests.
 *
 * Tests launched via `--extensionTestsPath` run inside the same extension host and use this API
 * to inspect internal extension state directly rather than driving the UI blindly.
 */
export interface VlxApi {
    loadSnapshot(snapshot: string): Promise<void>;
    rows(): HotSpotRow[];
    status(): string;
    /** Builds the JVM arguments to attach the agent for a capture targeting `output`. */
    agentVmArgs(output: string): string[];
}

export function activate(context: vscode.ExtensionContext): VlxApi {
    hotspots = new HotspotsProvider();
    context.subscriptions.push(
        vscode.window.registerTreeDataProvider('vlxHotspots', hotspots),
        vscode.commands.registerCommand('vlx.armLaunch', armLaunch),
        vscode.commands.registerCommand('vlx.copyVmArgs', copyVmArgs),
        vscode.commands.registerCommand('vlx.showHotspots', showHotspots),
        vscode.commands.registerCommand('vlx.refreshHotspots', () => hotspots.refresh()),
        vscode.commands.registerCommand('vlx.openInBrowser', openCurrentInBrowser),
        vscode.commands.registerCommand('vlx.jumpToSource', jumpToSource),
        vscode.debug.registerDebugConfigurationProvider('java', {
            resolveDebugConfiguration: attachAgent,
        }),
        vscode.debug.onDidTerminateDebugSession(onSessionEnd),
        { dispose: shutdown },
    );

    return {
        loadSnapshot,
        rows: () => hotspots.getChildren(),
        status: () => hotspots.status(),
        agentVmArgs: (output: string) => vmArgs(optionsFromSettings(output)),
    };
}

export function deactivate(): void {
    shutdown();
}

// ---------------- Agent Attachment ----------------

/**
 * Arms agent attachment for the next Java launch only.
 *
 * Keeping it one-shot prevents regular runs from silently incurring profiling overhead later.
 */
function armLaunch(): void {
    if (!agentLibrary()) {
        vscode.window.showErrorMessage(missingMessage('native agent library'));
        return;
    }
    armed = true;
    vscode.window.showInformationMessage(
        'The vlx agent will be attached on the next Java launch, and Hot Spots will be displayed after exit.');
}

/**
 * Injects agent VM arguments into the resolved Java debug configuration just before launch.
 *
 * This avoids modifying the user's `launch.json`, which would commit machine-specific absolute
 * `-agentpath` paths into version control and break launches for other developers.
 */
function attachAgent(
    _folder: vscode.WorkspaceFolder | undefined,
    config: vscode.DebugConfiguration,
): vscode.DebugConfiguration {
    if (!armed) {
        return config;
    }
    armed = false;
    try {
        const snapshot = snapshotFor(String(config.name ?? 'launch'));
        const args = vmArgs(optionsFromSettings(snapshot));
        const existing = typeof config.vmArgs === 'string' ? `${config.vmArgs} ` : '';
        config.vmArgs = existing + args.join(' ');
        pendingSnapshot = snapshot;
        return config;
    } catch (error) {
        vscode.window.showErrorMessage(String(error instanceof Error ? error.message : error));
        return config;
    }
}

/** Loads the captured snapshot once the profiled Java session terminates. */
async function onSessionEnd(): Promise<void> {
    const snapshot = pendingSnapshot;
    pendingSnapshot = undefined;
    if (!snapshot) {
        return;
    }
    // The agent flushes the snapshot at JVM shutdown, so the session end event may arrive slightly early
    const ready = await waitForSnapshot(snapshot);
    if (!ready) {
        vscode.window.showWarningMessage(
            `Timed out after 20s waiting for snapshot file: ${snapshot}. `
            + 'The process may have been forcibly terminated before the agent could flush the snapshot.');
        return;
    }
    await loadSnapshot(snapshot);
}

async function waitForSnapshot(snapshot: string): Promise<boolean> {
    const deadline = Date.now() + 20_000;
    let lastSize = -1;
    while (Date.now() < deadline) {
        const size = fs.existsSync(snapshot) ? fs.statSync(snapshot).size : -1;
        // Require two consecutive identical non-zero sizes; checking existence alone risks reading
        // a partially written file and surfacing a misleading "invalid snapshot format" error.
        if (size > 0 && size === lastSize) {
            return true;
        }
        lastSize = size;
        await new Promise((resolve) => setTimeout(resolve, 200));
    }
    return false;
}

/**
 * Generates agent VM arguments, copies them to the clipboard, and opens them in a new editor tab.
 *
 * Provides a clean way to paste into `launch.json` manually without the extension modifying
 * tracked repository files with machine-local absolute paths.
 */
async function copyVmArgs(): Promise<void> {
    const folders = vscode.workspace.workspaceFolders;
    if (!folders || folders.length === 0) {
        vscode.window.showErrorMessage('Open a workspace folder before running this command.');
        return;
    }
    let args: string[];
    try {
        args = vmArgs(optionsFromSettings(snapshotFor('launch')));
    } catch (error) {
        vscode.window.showErrorMessage(String(error instanceof Error ? error.message : error));
        return;
    }
    const text = args.join(' ');
    await vscode.env.clipboard.writeText(text);
    const document = await vscode.workspace.openTextDocument({
        content: text, language: 'plaintext',
    });
    await vscode.window.showTextDocument(document, { preview: false });
    vscode.window.showInformationMessage(
        'Agent VM arguments copied to clipboard for launch.json vmArgs. '
        + 'These arguments contain machine-local absolute paths and must be regenerated on other machines.');
}

// ---------------- Hot Spots View ----------------

async function showHotspots(): Promise<void> {
    const chosen = await vscode.window.showOpenDialog({
        canSelectMany: false,
        openLabel: 'Open Snapshot',
        filters: { 'vlx Snapshots': ['vlxsnap'] },
        defaultUri: vscode.Uri.file(path.join(workspaceDir(), '.vlx')),
    });
    if (!chosen || chosen.length === 0) {
        return;
    }
    await loadSnapshot(chosen[0].fsPath);
}

/** Loads Hot Spots from a snapshot into the sidebar tree view. */
export async function loadSnapshot(snapshot: string): Promise<void> {
    try {
        await hotspots.load(snapshot);
        vscode.window.showInformationMessage(hotspots.status());
    } catch (error) {
        vscode.window.showErrorMessage(
            `Failed to load Hot Spots: ${error instanceof Error ? error.message : String(error)}`);
    }
}

async function jumpToSource(row: HotSpotRow): Promise<void> {
    const result = await jumpTo(row);
    if (!result.ok) {
        vscode.window.showWarningMessage(result.message);
    }
}

async function openCurrentInBrowser(): Promise<void> {
    const snapshot = hotspots.snapshot();
    if (!snapshot) {
        vscode.window.showWarningMessage(
            'No snapshot is currently open. Use "vlx: Open Snapshot Hot Spots" to open one first.');
        return;
    }
    await openInBrowser(snapshot);
}
