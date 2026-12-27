import * as vscode from 'vscode';
import { HotSpotRow } from './cli';

/**
 * Navigates from a Hot Spots row to its source declaration.
 *
 * Navigation jumps to the method declaration line. Because Hot Spots are aggregated per method,
 * samples for a method may fall on many lines and there is no single "hot line" to jump to.
 * Line-level breakdown belongs to the Call Tree and Flame Graph views in the browser UI.
 *
 * Resolution uses two steps: first query the document symbol provider (accurate when a Java
 * language extension is installed), then fall back to a declaration regex when no language
 * service is available (this extension does not require a Java language extension). The returned
 * result records which strategy succeeded.
 */

export interface JumpResult {
    ok: boolean;
    /** Resolution strategy used: language service symbols, regex text search, or file top fallback. */
    via?: 'symbol' | 'text' | 'file';
    /** Zero-based target line number. */
    line?: number;
    file?: string;
    message: string;
}

/** Splits `com.example.Foo$Inner.bar()` into `{ className, methodName }`. */
export function splitMethod(label: string): { className: string; methodName: string } | undefined {
    const paren = label.indexOf('(');
    const head = paren < 0 ? label : label.substring(0, paren);
    const dot = head.lastIndexOf('.');
    if (dot <= 0 || dot + 1 >= head.length) {
        return undefined;
    }
    return { className: head.substring(0, dot), methodName: head.substring(dot + 1) };
}

/** Derives the Java source file name; inner classes map to their outermost enclosing class. */
function sourceFileName(className: string): string {
    const simple = className.substring(className.lastIndexOf('.') + 1);
    const outer = simple.split('$')[0];
    return `${outer}.java`;
}

/** Checks whether a file path matches the class's package directory suffix. */
function matchesPackage(fsPath: string, className: string): boolean {
    const lastDot = className.lastIndexOf('.');
    if (lastDot < 0) {
        return true;
    }
    const packagePath = className.substring(0, lastDot).replace(/\./g, '/');
    return fsPath.replace(/\\/g, '/').includes(`/${packagePath}/`);
}

/** Finds the workspace source file for a class, or returns `undefined` if not present. */
export async function findSourceFile(className: string): Promise<vscode.Uri | undefined> {
    const found = await vscode.workspace.findFiles(
        `**/${sourceFileName(className)}`, '**/{node_modules,out,build,target}/**', 50);
    if (found.length === 0) {
        return undefined;
    }
    const exact = found.find((uri) => matchesPackage(uri.fsPath, className));
    return exact ?? found[0];
}

/**
 * Locates the method declaration line inside a document.
 *
 * Queries the document symbol provider first (most accurate when a Java language service is
 * active), and falls back to regex matching for a method declaration when unavailable.
 */
export async function findMethodLine(
    document: vscode.TextDocument, methodName: string,
): Promise<{ line: number; via: 'symbol' | 'text' } | undefined> {
    const symbols = await vscode.commands.executeCommand<vscode.DocumentSymbol[]>(
        'vscode.executeDocumentSymbolProvider', document.uri);
    const fromSymbols = symbols ? searchSymbols(symbols, methodName) : undefined;
    if (fromSymbols !== undefined) {
        return { line: fromSymbols, via: 'symbol' };
    }

    // <clinit> is a static initializer block with no method identifier in source.
    if (methodName === '<clinit>') {
        return { line: 0, via: 'text' };
    }
    // <init> is a constructor, declared using the simple class name in source.
    const name = methodName === '<init>' ? simpleClassName(document) : methodName;
    const pattern = declarationPattern(name);
    for (let i = 0; i < document.lineCount; i++) {
        const text = document.lineAt(i).text;
        const trimmed = text.trimStart();
        if (trimmed.startsWith('*') || trimmed.startsWith('//')) {
            continue;
        }
        const match = pattern.exec(text);
        if (match && !isCallSite(match[1])) {
            return { line: i, via: 'text' };
        }
    }
    return undefined;
}

/**
 * Checks whether the token immediately before the method name indicates a call site.
 *
 * For example, in `return slowHash(x);`, `return` matches the same character class as a return
 * type, so statement keywords are excluded explicitly.
 */
function isCallSite(prefix: string | undefined): boolean {
    const last = (prefix ?? '').trim().split(/\s+/).pop() ?? '';
    return ['return', 'new', 'throw', 'else', 'case', 'assert', 'yield'].includes(last);
}

/**
 * Builds a heuristic regex matching a Java method or constructor declaration line.
 *
 * Designed to exclude call sites such as `total += slowHash(i);`: the method name must be
 * preceded by modifiers or a return type rather than operators like `+=` or `.`. When a Java
 * language extension is installed, symbol lookup runs first and this regex is only a fallback.
 */
function declarationPattern(name: string): RegExp {
    const modifiers = '(?:public|protected|private|static|final|abstract|synchronized'
        + '|native|default|strictfp)';
    return new RegExp(
        `^\\s*(?:@\\w+(?:\\([^)]*\\))?\\s*)*(?:${modifiers}\\s+)*`
        + `([\\w$<>\\[\\],.?\\s]+\\s+)?${escapeRegExp(name)}\\s*\\(`);
}

/** Derives the outermost simple class name from the `.java` file name. */
function simpleClassName(document: vscode.TextDocument): string {
    const base = document.uri.path.substring(document.uri.path.lastIndexOf('/') + 1);
    return base.replace(/\.java$/, '');
}

function searchSymbols(symbols: vscode.DocumentSymbol[], methodName: string): number | undefined {
    for (const symbol of symbols) {
        const isMethod = symbol.kind === vscode.SymbolKind.Method
            || symbol.kind === vscode.SymbolKind.Function
            || symbol.kind === vscode.SymbolKind.Constructor;
        if (isMethod && symbol.name.replace(/\(.*$/, '') === methodName) {
            return symbol.selectionRange.start.line;
        }
        const nested = searchSymbols(symbol.children, methodName);
        if (nested !== undefined) {
            return nested;
        }
    }
    return undefined;
}

function escapeRegExp(text: string): string {
    return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/** Navigates to the method declaration, returning an explanatory message if navigation fails. */
export async function jumpTo(row: HotSpotRow): Promise<JumpResult> {
    const parts = splitMethod(row.method);
    if (!parts) {
        return { ok: false, message: `Could not parse method name: ${row.method}` };
    }
    const uri = await findSourceFile(parts.className);
    if (!uri) {
        return {
            ok: false,
            message: `Source file for ${parts.className} was not found in the workspace. `
                + 'It likely belongs to the JDK or an external dependency.',
        };
    }
    const document = await vscode.workspace.openTextDocument(uri);
    const hit = await findMethodLine(document, parts.methodName);
    const line = hit ? hit.line : 0;
    const editor = await vscode.window.showTextDocument(document, { preview: false });
    const position = new vscode.Position(line, 0);
    editor.selection = new vscode.Selection(position, position);
    editor.revealRange(new vscode.Range(position, position), vscode.TextEditorRevealType.InCenter);

    if (!hit) {
        return {
            ok: true,
            via: 'file',
            line,
            file: uri.fsPath,
            message: `Opened ${uri.fsPath}, but ${parts.methodName} was not found; positioned at line 1.`,
        };
    }
    return {
        ok: true,
        via: hit.via,
        line,
        file: uri.fsPath,
        message: `${uri.fsPath}:${line + 1}`,
    };
}
