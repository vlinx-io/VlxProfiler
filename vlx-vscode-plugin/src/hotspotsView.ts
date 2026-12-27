import * as path from 'path';
import * as vscode from 'vscode';
import { HotSpotRow, hotspots, humanNanos } from './cli';

/** Sidebar tree view: one method per row; clicking a row jumps to its source declaration. */
export class HotspotsProvider implements vscode.TreeDataProvider<HotSpotRow> {

    private readonly changed = new vscode.EventEmitter<void>();
    readonly onDidChangeTreeData = this.changed.event;

    private rows: HotSpotRow[] = [];
    private snapshotPath: string | undefined;
    private note = '';

    /** Returns the currently loaded snapshot path, used when launching `vlx-server`. */
    snapshot(): string | undefined {
        return this.snapshotPath;
    }

    /** Loads Hot Spots from a snapshot and retains any error message in the status note. */
    async load(snapshot: string): Promise<void> {
        const limit = vscode.workspace.getConfiguration('vlx').get<number>('hotspotLimit', 200);
        this.snapshotPath = snapshot;
        try {
            this.rows = await hotspots(snapshot, limit);
            this.note = `${path.basename(snapshot)}: ${this.rows.length} methods`;
        } catch (error) {
            this.rows = [];
            this.note = String(error instanceof Error ? error.message : error);
            throw error;
        } finally {
            this.changed.fire();
        }
    }

    /** Reloads the currently open snapshot. */
    async refresh(): Promise<void> {
        if (this.snapshotPath) {
            await this.load(this.snapshotPath);
        }
    }

    /** One-line summary of the current tree state. */
    status(): string {
        return this.note;
    }

    getTreeItem(row: HotSpotRow): vscode.TreeItem {
        const item = new vscode.TreeItem(
            `${row.rank}. ${row.method}`, vscode.TreeItemCollapsibleState.None);
        item.description = `${humanNanos(row.selfNanos)} · ${row.selfPercent.toFixed(1)}%`;
        item.tooltip = [
            row.method,
            `Self time: ${humanNanos(row.selfNanos)}`,
            `Total time: ${humanNanos(row.totalNanos)}`,
            `Samples: ${row.samples}`,
        ].join('\n');
        item.command = {
            command: 'vlx.jumpToSource',
            title: 'Jump to Source',
            arguments: [row],
        };
        return item;
    }

    getChildren(element?: HotSpotRow): HotSpotRow[] {
        return element ? [] : this.rows;
    }
}
