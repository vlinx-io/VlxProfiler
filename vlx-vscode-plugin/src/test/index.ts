import * as assert from 'assert';
import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import type { VlxApi } from '../extension';

/**
 * End-to-end integration test executed inside a real VS Code extension host.
 *
 * Launched by VS Code (`code --extensionDevelopmentPath=... --extensionTestsPath=...`), running
 * against the real `vlx-cli`, a real `.vlxsnap` snapshot, and the real VS Code editor APIs rather
 * than mocking functions in plain Node.js.
 *
 * Required environment variables:
 *   VLX_TEST_SNAPSHOT  Path to a real snapshot file
 *   VLX_TEST_REPORT    Optional path to write a plain-text verification report
 */

const lines: string[] = [];

function note(text: string): void {
    lines.push(text);
    console.log(`[vlx-test] ${text}`);
}

export async function run(): Promise<void> {
    const report = process.env.VLX_TEST_REPORT;
    let failure: unknown;
    try {
        await check();
        note('Result: PASS');
    } catch (error) {
        failure = error;
        // Record the failure reason in the report so failures show the exact failing step
        // rather than only a non-zero exit code.
        note(`Result: FAIL - ${error instanceof Error ? error.message : String(error)}`);
    }
    if (report) {
        fs.writeFileSync(report, lines.join('\n') + '\n', 'utf8');
    }
    if (failure) {
        throw failure;
    }
}

async function check(): Promise<void> {
    note(`VS Code version: ${vscode.version}`);

    const extension = vscode.extensions.getExtension<VlxApi>('vlinx.vlx-profiler');
    assert.ok(extension, 'Extension vlinx.vlx-profiler was not recognized by VS Code');
    const api = await extension.activate();
    note(`Extension activated: ${extension.id} ${extension.packageJSON.version}`);

    // 1. Verify all expected commands are registered
    const registered = await vscode.commands.getCommands(true);
    const expected = [
        'vlx.armLaunch', 'vlx.copyVmArgs', 'vlx.showHotspots',
        'vlx.refreshHotspots', 'vlx.openInBrowser', 'vlx.jumpToSource',
    ];
    for (const command of expected) {
        assert.ok(registered.includes(command), `Command not registered: ${command}`);
    }
    note(`All ${expected.length} commands registered: ${expected.join(', ')}`);

    // 2. Verify agent VM argument generation
    const snapshot = process.env.VLX_TEST_SNAPSHOT;
    assert.ok(snapshot && fs.existsSync(snapshot),
        `Snapshot referenced by VLX_TEST_SNAPSHOT does not exist: ${snapshot}`);
    const outPath = path.join(path.dirname(snapshot), 'from-vscode.vlxsnap');
    const args = api.agentVmArgs(outPath);
    const agentPath = args.find((a) => a.startsWith('-agentpath:'));
    assert.ok(agentPath, `Missing -agentpath argument; got ${JSON.stringify(args)}`);
    assert.ok(agentPath.includes('libvlxagent'),
        `-agentpath does not reference the native agent library: ${agentPath}`);
    assert.ok(agentPath.includes(`output=${outPath}`),
        `-agentpath has unexpected output path: ${agentPath}`);
    assert.ok(args.includes('-Djava.awt.headless=true'), 'Missing -Djava.awt.headless=true');
    note(`Agent VM arg: ${agentPath}`);
    note(`Additional VM args: ${args.filter((a) => !a.startsWith('-agentpath:')).join(' ')}`);

    // 3. Hot Spots: invoke real vlx-cli and parse its CSV output
    await api.loadSnapshot(snapshot);
    const rows = api.rows();
    assert.ok(rows.length > 0, 'No Hot Spots rows were loaded');
    note(`Loaded ${rows.length} Hot Spots rows; #1 is ${rows[0].method}`
        + ` (self ${rows[0].selfNanos} ns, ${rows[0].selfPercent}%)`);
    assert.strictEqual(rows[0].method, 'com.example.DemoApp.slowHash()',
        `Expected top Hot Spot to be the demo workload method, got ${rows[0].method}`);

    // 4. Jump from a Hot Spot row to its method declaration in source
    await vscode.commands.executeCommand('vlx.jumpToSource', rows[0]);
    const editor = vscode.window.activeTextEditor;
    assert.ok(editor, 'No active text editor after jumping to source');
    const opened = editor.document.uri.fsPath;
    assert.ok(opened.endsWith(path.join('com', 'example', 'DemoApp.java')),
        `Navigated to unexpected file: ${opened}`);
    const line = editor.selection.active.line;
    const text = editor.document.lineAt(line).text;
    note(`Jumped to ${opened}:${line + 1}: ${text.trim()}`);
    // Verify we landed on the method declaration itself rather than a call site mentioning slowHash.
    assert.ok(/\bstatic\s+long\s+slowHash\s*\(/.test(text),
        `Expected cursor on slowHash declaration line, got: ${text.trim()}`);
}
