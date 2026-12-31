import { strict as assert } from "node:assert";
import { mkdir, readFile, readdir, rm, stat, writeFile } from "node:fs/promises";
import { basename, isAbsolute, relative, sep } from "node:path";
import { CancellationToken, CancellationTokenSource, Emitter } from "vscode-jsonrpc/node";
import { URI, Utils } from "vscode-uri";
import {
    acceptPrompt, focusNext, notifications, resetPrompts, showInputBox, showMessage, showQuickPick, until,
} from "./EditorPrompts";
import { EditorPanel, closeWebviews, webviewTabs } from "./EditorWebviews";
import { debug } from "./EditorDebug";

export { CancellationToken, CancellationTokenSource, Emitter as EventEmitter, debug };
export { DebugAdapterExecutable } from "./EditorDebug";
export const Uri = Object.assign(URI, { joinPath: Utils.joinPath });
export enum FileType { File = 1, Directory = 2 }
export enum QuickPickItemKind { Separator = -1 }
export enum ViewColumn { Beside = -2 }
export enum TreeItemCollapsibleState { None = 0, Collapsed = 1, Expanded = 2 }
export enum ProgressLocation { Notification = 15 }
export enum TestRunProfileKind { Run = 1 }
export enum DebugConfigurationProviderTriggerKind { Dynamic = 2 }
export class CancellationError extends Error {}
export class TreeItem {
    constructor(readonly label: string, readonly collapsibleState = TreeItemCollapsibleState.None) {}
}
export class ThemeIcon {
    constructor(readonly id: string) {}
}

export class Position {
    constructor(readonly line: number, readonly character: number) {}
    isEqual(other: Position): boolean { return this.line === other.line && this.character === other.character; }
}

export class Range {
    readonly start: Position;
    readonly end: Position;
    constructor(start: Position | number, end: Position | number, lastLine?: number, lastCharacter?: number) {
        this.start = typeof start === "number" ? new Position(start, end as number) : start;
        this.end = typeof end === "number" ? new Position(lastLine!, lastCharacter!) : end;
        if (this.start.line > this.end.line || this.start.line === this.end.line && this.start.character > this.end.character) {
            [this.start, this.end] = [this.end, this.start];
        }
    }
    isEqual(other: Range): boolean { return this.start.isEqual(other.start) && this.end.isEqual(other.end); }
    get isEmpty(): boolean { return this.start.isEqual(this.end); }
}

export class DocumentLink {
    constructor(readonly range: Range, readonly target: URI) {}
}

export class TextEdit {
    constructor(readonly range: Range, readonly newText: string) {}
}

export class WorkspaceEdit {
    private readonly files = new Map<string, readonly TextEdit[]>();
    set(uri: URI, edits: readonly TextEdit[]): void { this.files.set(uri.toString(), edits); }
    get(uri: URI): readonly TextEdit[] { return this.files.get(uri.toString()) ?? []; }
}

export class FileSystemError extends Error {
    constructor(readonly code: string, message: string) { super(message); }
    static FileNotFound(uri: URI): FileSystemError { return new FileSystemError("FileNotFound", uri.toString()); }
}

class Document {
    isDirty = false;
    isClosed = false;
    version = 1;
    languageId: string;
    constructor(readonly uri: URI, private text: string) {
        this.languageId = uri.path.endsWith(".sarga") ? "sarga" : "plaintext";
    }
    get fileName(): string { return this.uri.fsPath; }
    getText(range?: Range): string {
        return range ? this.text.slice(this.offsetAt(range.start), this.offsetAt(range.end)) : this.text;
    }
    positionAt(offset: number): Position {
        const lines = this.text.slice(0, offset).split("\n");
        return new Position(lines.length - 1, lines.at(-1)!.length);
    }
    offsetAt(position: Position): number {
        return this.text.split("\n").slice(0, position.line).reduce((total, line) => total + line.length + 1, position.character);
    }
    validateRange(range: Range): Range {
        const lines = this.text.split("\n");
        const clamp = (position: Position) => {
            if (position.line >= lines.length) return this.positionAt(this.text.length);
            return new Position(Math.max(0, position.line), Math.max(0, Math.min(position.character, lines[position.line]?.length ?? 0)));
        };
        return new Range(clamp(range.start), clamp(range.end));
    }
    apply(edits: readonly TextEdit[]): void {
        const changes = edits.map(edit => ({
            start: this.offsetAt(edit.range.start), end: this.offsetAt(edit.range.end), text: edit.newText,
        })).sort((left, right) => right.start - left.start);
        for (const change of changes) this.text = this.text.slice(0, change.start) + change.text + this.text.slice(change.end);
        this.version++;
        this.isDirty = true;
        changedDocument.fire(this);
    }
}

interface DocumentView { document: Document; selection: Range }
interface LinkProvider { provideDocumentLinks(document: Document): DocumentLink[] }
const providers = new Map<string, { provideTextDocumentContent(uri: URI): string | undefined }>();
const links = new Map<string, LinkProvider>();
const documents = new Map<string, Document>();
const textTabs = new Map<Document, { label: string; document: Document }>();
const fileTabs: { label: string; resource: URI }[] = [];
export const explorerSelections: URI[] = [];
const handlers = new Map<string, (...args: unknown[]) => unknown>();
const sidebarProviders = new Map<string, { resolveWebviewView(view: EditorPanel): void }>();
const opened = new Emitter<Document>();
const closed = new Emitter<Document>();
const changedFolders = new Emitter<unknown>();
const changedEditor = new Emitter<DocumentView | undefined>();
const changedSelection = new Emitter<DocumentView>();
const changedDocument = new Emitter<Document>();
let root: URI;
let folders: readonly URI[] = [];

export function setFolders(next: readonly URI[]): void {
    folders = next;
    changedFolders.fire(undefined);
}

export function openSidebar(id: string): EditorPanel | undefined {
    const provider = sidebarProviders.get(id);
    if (!provider) return undefined;
    const sidebar = new EditorPanel(id, false);
    provider.resolveWebviewView(sidebar);
    return sidebar;
}
export function registeredCommand(id: string): boolean { return handlers.has(id); }

function register<K, T>(map: Map<K, T>, key: K, value: T) {
    map.set(key, value);
    return { dispose() { if (map.get(key) === value) map.delete(key); } };
}

const file = (uri: URI): string => {
    assert.equal(uri.scheme, "file");
    assert.equal(uri.authority, "");
    return uri.fsPath;
};

async function fileStat(uri: URI) {
    try {
        const entry = await stat(file(uri));
        return { type: entry.isDirectory() ? FileType.Directory : FileType.File, size: entry.size,
            ctime: entry.ctimeMs, mtime: entry.mtimeMs };
    } catch (failure) {
        if ((failure as NodeJS.ErrnoException).code === "ENOENT") throw FileSystemError.FileNotFound(uri);
        throw failure;
    }
}

const userSettings = new Map<string, unknown>();
export const ConfigurationTarget = { Global: 1 } as const;

export const workspace = {
    isTrusted: true,
    onDidGrantWorkspaceTrust: (_listener: () => void) => ({ dispose() {} }),
    get workspaceFolders() { return folders.map((uri, index) => ({ uri, name: basename(uri.fsPath), index })); },
    get textDocuments() { return [...documents.values()]; },
    getWorkspaceFolder(uri: URI) {
        if (uri.scheme !== "file") return undefined;
        return this.workspaceFolders.filter(folder => {
            const suffix = relative(folder.uri.fsPath, uri.fsPath);
            return !isAbsolute(suffix) && suffix !== ".." && !suffix.startsWith(`..${sep}`);
        }).sort((left, right) => right.uri.fsPath.length - left.uri.fsPath.length)[0];
    },
    getConfiguration: (section: string) => ({
        get: (name: string, fallback?: unknown) => userSettings.get(section + "." + name) ?? fallback,
        inspect: (name: string) => ({ globalValue: userSettings.get(section + "." + name) }),
        update: async (name: string, value: unknown, target: number) => {
            if (target !== 1) throw new Error("The fixture only writes user settings.");
            userSettings.set(section + "." + name, value);
        },
    }),
    registerTextDocumentContentProvider: (scheme: string, provider: Parameters<typeof providers.set>[1]) => register(providers, scheme, provider),
    onDidOpenTextDocument: opened.event,
    onDidCloseTextDocument: closed.event,
    onDidChangeWorkspaceFolders: changedFolders.event,
    onDidChangeTextDocument: changedDocument.event,
    async openTextDocument(uri: URI): Promise<Document> {
        const key = uri.toString();
        const existing = documents.get(key);
        if (existing) return existing;
        const value = uri.scheme === "file" ? await readFile(file(uri), "utf8") : providers.get(uri.scheme)?.provideTextDocumentContent(uri);
        assert.notEqual(value, undefined, `Missing document provider for ${uri}`);
        const document = new Document(uri, value!);
        documents.set(key, document);
        opened.fire(document);
        return document;
    },
    async applyEdit(edit: WorkspaceEdit): Promise<boolean> {
        for (const document of documents.values()) {
            const changes = edit.get(document.uri);
            if (changes.length) document.apply(changes);
        }
        return true;
    },
    fs: {
        stat: fileStat,
        readFile: (uri: URI) => readFile(file(uri)),
        writeFile: (uri: URI, data: Uint8Array) => writeFile(file(uri), data),
        createDirectory: (uri: URI) => mkdir(file(uri), { recursive: true }),
        delete: (uri: URI, options?: { recursive?: boolean }) => rm(file(uri), { recursive: options?.recursive ?? false }),
        async readDirectory(uri: URI) {
            return (await readdir(file(uri), { withFileTypes: true }))
                .map(item => [item.name, item.isDirectory() ? FileType.Directory : FileType.File]);
        },
    },
};

export const CodeActionTriggerKind = { Invoke: 1, Automatic: 2 } as const;

export class CodeActionKind {
    static readonly Refactor = new CodeActionKind("refactor");
    static readonly RefactorExtract = CodeActionKind.Refactor.append("extract");
    static readonly RefactorInline = CodeActionKind.Refactor.append("inline");
    static readonly RefactorRewrite = CodeActionKind.Refactor.append("rewrite");

    constructor(readonly value: string) {}

    append(part: string) { return new CodeActionKind(this.value + "." + part); }
    contains(other: CodeActionKind) { return this.value === other.value || other.value.startsWith(this.value + "."); }
}

export class CodeAction {
    command?: { command: string; title: string; arguments?: unknown[] };
    constructor(readonly title: string, readonly kind: CodeActionKind) {}
}

const editorCodeActions = new Map<string, unknown>();
export function codeActionProvider(selector: string): unknown { return editorCodeActions.get(selector); }

export const languages = {
    registerCodeActionsProvider: ({ pattern }: { pattern: string }, provider: unknown) =>
        register(editorCodeActions, pattern, provider),
    registerDocumentLinkProvider: ({ scheme }: { scheme: string }, provider: LinkProvider) => register(links, scheme, provider),
    async setTextDocumentLanguage(document: Document, language: string) {
        document.languageId = language;
        return document;
    },
};

export const window = {
    activeTextEditor: undefined as DocumentView | undefined,
    showQuickPick, showInputBox,
    showInformationMessage: showMessage, showWarningMessage: showMessage, showErrorMessage: showMessage,
    createOutputChannel: () => ({ info() {}, warn() {}, error() {}, appendLine() {}, show() {}, dispose() {} }),
    registerWebviewViewProvider: (id: string, provider: { resolveWebviewView(view: EditorPanel): void }) =>
        register(sidebarProviders, id, provider),
    showWorkspaceFolderPick: async () => workspace.workspaceFolders[0],
    onDidChangeActiveTextEditor: changedEditor.event,
    onDidChangeTextEditorSelection: changedSelection.event,
    showOpenDialog: async () => [root],
    createWebviewPanel: (_kind: string, label: string) => new EditorPanel(label),
    async showTextDocument(document: Document, options?: { selection?: Range; preserveFocus?: boolean }) {
        textTabs.set(document, { label: basename(document.uri.path), document });
        const editor = { document, selection: options?.selection ?? new Range(0, 0, 0, 0) };
        this.activeTextEditor = editor;
        changedEditor.fire(editor);
        return editor;
    },
    withProgress: <T>(_options: unknown, task: (progress: { report(): void }, token: CancellationToken) => Promise<T>) =>
        task({ report() {} }, CancellationToken.None),
    tabGroups: {
        get all() { return [{ tabs: [...textTabs.values(), ...fileTabs, ...webviewTabs()] }]; },
        async close(tab: EditorPanel | { document: Document } | { resource: URI }) {
            if (tab instanceof EditorPanel) tab.dispose();
            else if ("document" in tab) closeDocument(tab.document);
            else {
                const index = fileTabs.findIndex(item => item.resource.toString() === tab.resource.toString());
                if (index >= 0) fileTabs.splice(index, 1);
            }
            return true;
        },
    },
};

export function selectRange(range: Range): void {
    assert.ok(window.activeTextEditor);
    window.activeTextEditor.selection = range;
    changedSelection.fire(window.activeTextEditor);
}

function closeDocument(document: Document): void {
    document.isClosed = true;
    documents.delete(document.uri.toString());
    textTabs.delete(document);
    if (window.activeTextEditor?.document === document) {
        window.activeTextEditor = undefined;
        changedEditor.fire(undefined);
    }
    closed.fire(document);
}

export const env = { openExternal: async (_uri: URI) => true };

type TestItem = { id: string; label: string; uri?: URI; description?: string };
type RunHandler = (request: TestRunRequest, cancellation: CancellationToken) => Promise<void>;
export class TestRunRequest {
    constructor(readonly include?: readonly TestItem[], readonly exclude?: readonly TestItem[],
        readonly profile?: { runHandler: RunHandler }) {}
}
export class TestMessage { constructor(readonly message: string) {} }
const nativeTests = new Set<TestController>();

class TestController {
    private readonly entries = new Map<string, TestItem>();
    readonly outcomes = new Map<string, string>();
    defaultRun?: RunHandler;
    refreshHandler?: () => Promise<void>;
    readonly items = {
        add: (item: TestItem) => this.entries.set(item.id, item),
        get: (id: string) => this.entries.get(id),
        delete: (id: string) => this.entries.delete(id),
        forEach: (callback: (item: TestItem) => void) => this.entries.forEach(callback),
    };
    createTestItem(id: string, label: string, uri?: URI): TestItem { return { id, label, uri }; }
    createRunProfile(label: string, _kind: number, runHandler: RunHandler, isDefault = false) {
        if (isDefault) this.defaultRun = runHandler;
        return { label, runHandler, dispose() {} };
    }
    createTestRun() {
        const update = (state: string) => (item: TestItem) => this.outcomes.set(item.id, state);
        return {
            enqueued: update("enqueued"), started: update("started"), passed: update("passed"),
            failed: update("failed"), errored: update("error"), skipped: update("skipped"), appendOutput() {}, end() {},
        };
    }
    dispose() { nativeTests.delete(this); }
}

export const tests = {
    createTestController: () => {
        const controller = new TestController();
        nativeTests.add(controller);
        return controller;
    },
};

export async function assertTestExplorerItem(_port: string, label: string, outcome?: string, absent?: string): Promise<void> {
    await until(() => [...nativeTests].some(controller => {
        const rows: TestItem[] = [];
        controller.items.forEach(row => rows.push(row));
        return (!absent || rows.every(row => row.label !== absent)) &&
            rows.some(row => row.label === label && (!outcome || controller.outcomes.get(row.id) === outcome));
    }) ? true : undefined, `test item ${label} ${outcome ?? ""}`);
}

export const commands = {
    registerCommand: (id: string, handler: (...args: unknown[]) => unknown) => register(handlers, id, handler),
    async executeCommand(id: string, ...args: unknown[]): Promise<unknown> {
        const handler = handlers.get(id);
        if (handler) return handler(...args);
        switch (id) {
            case "workbench.action.acceptSelectedQuickOpenItem": return acceptPrompt();
            case "workbench.action.quickOpenSelectNext": return focusNext();
            case "workbench.action.closeActiveEditor":
                if (fileTabs.length) fileTabs.pop();
                else if (window.activeTextEditor) closeDocument(window.activeTextEditor.document);
                return;
            case "notifications.clearAll": notifications.length = 0; return;
            case "vscode.executeLinkProvider": {
                const uri = args[0] as URI;
                const document = await workspace.openTextDocument(uri);
                return links.get(uri.scheme)?.provideDocumentLinks(document) ?? [];
            }
            case "testing.runAll":
                for (const controller of nativeTests) await controller.defaultRun?.(new TestRunRequest(), CancellationToken.None);
                return;
            case "testing.refreshTests":
                for (const controller of nativeTests) await controller.refreshHandler?.();
                return;
            case "vscode.open": {
                const resource = args[0] as URI;
                await fileStat(resource);
                fileTabs.push({ label: basename(resource.fsPath), resource });
                return;
            }
            case "notifications.showList":
            case "notifications.hideList":
            case "workbench.view.extension.test":
            case "vscode.openFolder":
            case "revealFileInOS": return;
            case "revealInExplorer": {
                const resource = args[0] as URI;
                await fileStat(resource);
                explorerSelections.push(resource);
                return;
            }
            default: throw new Error(`The Node editor fixture has no command ${id}.`);
        }
    },
};

export function resetEditor(folder: URI): void {
    userSettings.clear();
    root = folder;
    folders = [folder];
    resetPrompts();
    closeWebviews();
    fileTabs.length = 0;
    explorerSelections.length = 0;
    for (const document of documents.values()) closeDocument(document);
    workspace.isTrusted = true;
}
