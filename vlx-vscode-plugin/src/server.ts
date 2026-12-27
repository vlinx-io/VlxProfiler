import { ChildProcess, spawn } from 'child_process';
import * as http from 'http';
import * as path from 'path';
import * as vscode from 'vscode';
import { javaExecutable, missingMessage, serverJar } from './paths';

/**
 * Launches `vlx-server` and opens a snapshot in the user's browser.
 *
 * The full interactive UI — Call Tree, Flame Graph, Heap Walker, Telemetries, and Probes — lives
 * in `vlx-server`; this extension simply starts the server and opens the session URL.
 */

let running: ChildProcess | undefined;
let runningPort = -1;

function port(): number {
    return vscode.workspace.getConfiguration('vlx').get<number>('serverPort', 19882);
}

export async function openInBrowser(snapshot: string): Promise<void> {
    const p = port();
    const base = `http://127.0.0.1:${p}`;

    // If the server is already running, reuse it and open a new session via its HTTP API
    // rather than restarting and invalidating existing browser tabs.
    if (running && running.exitCode === null && runningPort === p) {
        const id = await openSession(base, snapshot);
        if (id) {
            await vscode.env.openExternal(vscode.Uri.parse(`${base}/s/${id}`));
        } else {
            vscode.window.showErrorMessage(`vlx-server is running at ${base}, but failed to open this snapshot.`);
        }
        return;
    }

    const jar = serverJar();
    if (!jar) {
        vscode.window.showErrorMessage(missingMessage('vlx-server.jar'));
        return;
    }

    const child = spawn(javaExecutable(), [
        '-jar', jar,
        // Bind to loopback only: snapshots may contain full stack traces, SQL statements,
        // and heap object contents that should not be exposed over the network by default.
        '--host', '127.0.0.1',
        '--port', String(p),
        // The server opens the browser automatically once ready, so the extension does not need to
        '--open', path.resolve(snapshot),
    ], { detached: false, stdio: 'ignore' });

    child.on('error', (error) => {
        running = undefined;
        runningPort = -1;
        vscode.window.showErrorMessage(`Failed to start vlx-server: ${error.message}`);
    });
    running = child;
    runningPort = p;
    vscode.window.showInformationMessage(
        `Started vlx-server at 127.0.0.1:${p}. Open the browser to inspect all snapshot views.`);
}

/** Terminates the managed `vlx-server` process on extension shutdown to release the port. */
export function shutdown(): void {
    if (running && running.exitCode === null) {
        running.kill();
    }
    running = undefined;
    runningPort = -1;
}

/** Asks an already-running `vlx-server` instance to open an additional snapshot and returns its session ID. */
function openSession(base: string, snapshot: string): Promise<string | undefined> {
    const body = JSON.stringify({ path: path.resolve(snapshot) });
    return new Promise((resolve) => {
        const request = http.request(`${base}/api/sessions/open`, {
            method: 'POST',
            headers: {
                'Content-Type': 'application/json',
                'Content-Length': Buffer.byteLength(body),
            },
            timeout: 20_000,
        }, (response) => {
            let text = '';
            response.setEncoding('utf8');
            response.on('data', (chunk) => {
                text += chunk;
            });
            response.on('end', () => {
                if (response.statusCode !== 200) {
                    resolve(undefined);
                    return;
                }
                try {
                    resolve(JSON.parse(text).id);
                } catch {
                    resolve(undefined);
                }
            });
        });
        request.on('error', () => resolve(undefined));
        request.on('timeout', () => {
            request.destroy();
            resolve(undefined);
        });
        request.write(body);
        request.end();
    });
}
