import { isDeepStrictEqual } from "node:util";
import { realpath } from "node:fs/promises";
import { dirname, isAbsolute, relative, resolve, sep } from "node:path";
import * as vscode from "vscode";
import { LanguageClient, RenameRequest, TransportKind } from "vscode-languageclient/node";
import { staleEdit, VsCodeEditReview } from "./VsCodeEditReview";
import { serverCommand } from "./PackagedServers";
import { ProjectChange, ProjectSnapshot, SourceDialect, WorkflowReply, WorkspaceInventoryChange } from "./SargaProtocol";

const languageIds = { KOTLIN: "sarga-kotlin", JAVA: "sarga-java" } as const;
const baseLanguage = "sarga";
const managedLanguages = new Set([baseLanguage, ...Object.values(languageIds)]);

export class VsCodeSourceFeatures {
    readonly client: LanguageClient;
    private readonly subscriptions: vscode.Disposable[] = [];
    private readonly projects = new Map<string, ProjectChange>();
    private readonly changeEmitter = new vscode.EventEmitter<ProjectChange>();
    private readonly inventoryEmitter = new vscode.EventEmitter<WorkspaceInventoryChange>();
    private readonly inventorySequences = new Map<string, number>();
    private serial = Promise.resolve();
    private workspace = Promise.resolve<WorkspaceFolders>({ paths: new Map(), detached: new Set() });
    private stopped = false;

    readonly onProjectChanged = this.changeEmitter.event;
    readonly onInventoryChanged = this.inventoryEmitter.event;

    constructor(context: vscode.ExtensionContext, private readonly output: vscode.LogOutputChannel) {
        const executable = serverCommand(context, "language-server");
        this.client = new LanguageClient("sarga", "Sarga",
            { ...executable, transport: TransportKind.stdio },
            {
                documentSelector: [...managedLanguages].map(language => ({ language, scheme: "file", pattern: "**/*.sarga" })),
                outputChannel: output,
                synchronize: { configurationSection: "sarga" },
                middleware: {
                    async provideCodeActions(document, range, context, token, next) {
                        const actions = await next(document, range, context, token);
                        return actions?.filter(action => !("kind" in action) ||
                            !action.kind || !vscode.CodeActionKind.RefactorRewrite.contains(action.kind));
                    },
                    provideRenameEdits: (document, position, name, token) => this.reviewRename(document, position, name, token),
                },
            },
        );
    }

    private async reviewRename(document: vscode.TextDocument, position: vscode.Position, name: string,
        token: vscode.CancellationToken): Promise<vscode.WorkspaceEdit | undefined> {
        const version = document.version;
        const converter = this.client.code2ProtocolConverter;
        const request = {
            textDocument: converter.asTextDocumentIdentifier(document),
            position: converter.asPosition(position),
            newName: name,
        };
        const result = await this.client.sendRequest(RenameRequest.type, request, token);
        if (!result || token.isCancellationRequested) return undefined;
        if (document.isClosed || document.version !== version) throw staleEdit();
        const edits = VsCodeEditReview.from(result);
        if (!await edits.approve("Rename Sarga Symbol", token)) return undefined;
        if (document.isClosed || document.version !== version) throw staleEdit();
        const current = await this.client.sendRequest(RenameRequest.type, request, token);
        if (token.isCancellationRequested) return undefined;
        if (document.isClosed || document.version !== version || !isDeepStrictEqual(current, result)) throw staleEdit();
        return edits.workspaceEdit();
    }

    async start(): Promise<void> {
        this.captureFolders();
        this.subscriptions.push(
            this.client.onNotification("sarga/projectChanged", (change: ProjectChange) =>
                this.enqueue(() => this.applyChange(change))),
            this.client.onNotification("sarga/inventoryChanged", (change: WorkspaceInventoryChange) =>
                this.enqueue(() => this.applyInventoryChange(change))),
            vscode.workspace.onDidOpenTextDocument(document => this.enqueue(() => this.updateDocument(document))),
            vscode.workspace.onDidChangeWorkspaceFolders(() => {
                const workspace = this.captureFolders();
                void this.enqueue(() => this.removeDetachedProjects(workspace));
            }),
        );
        await this.client.start();
        await this.enqueue(() => this.updateDocuments());
    }

    async projectFor(resource: vscode.Uri): Promise<ProjectChange | undefined> {
        if (resource.scheme !== "file") return undefined;
        const document = await canonical(resource.fsPath);
        return this.nearestProject(document, await this.workspace);
    }

    private nearestProject(document: string, workspace: WorkspaceFolders): ProjectChange | undefined {
        let best: { root: string; change: ProjectChange } | undefined;
        for (const [root, change] of this.projects) {
            if (contains(root, document) && includesProject(root, workspace) && (!best || root.length > best.root.length)) {
                best = { root, change };
            }
        }
        return best?.change;
    }

    async openProject(root: vscode.Uri): Promise<WorkflowReply<ProjectSnapshot>> {
        return this.client.sendRequest("sarga/project/open", { root: root.toString() });
    }

    async selectDialect(document: vscode.TextDocument, dialect?: SourceDialect): Promise<void> {
        const language = dialect ? languageIds[dialect] : baseLanguage;
        if (!document.isClosed && document.languageId !== language) {
            await vscode.languages.setTextDocumentLanguage(document, language);
        }
    }

    async stop(): Promise<void> {
        if (this.stopped) return;
        this.stopped = true;
        for (const subscription of this.subscriptions.splice(0)) subscription.dispose();
        await this.serial;
        await this.client.dispose();
        this.changeEmitter.dispose();
        this.inventoryEmitter.dispose();
        this.inventorySequences.clear();
        this.projects.clear();
    }

    private enqueue(change: () => Promise<void>): Promise<void> {
        this.serial = this.serial.then(async () => {
            if (!this.stopped) await change();
        }).catch((failure: unknown) => this.output.error(String(failure)));
        return this.serial;
    }

    private captureFolders(): Promise<WorkspaceFolders> {
        const folders = (vscode.workspace.workspaceFolders ?? []).map(folder => folder.uri).filter(uri => uri.scheme === "file");
        this.workspace = this.workspace.then(async previous => {
            const paths = new Map(await Promise.all(folders.map(async uri =>
                [uri.toString(), previous.paths.get(uri.toString()) ?? await canonical(uri.fsPath)] as const,
            )));
            const attached = [...paths.values()];
            const detached = new Set([...previous.detached, ...previous.paths.values()].filter(path =>
                !attached.some(folder => contains(folder, path)),
            ));
            return { paths, detached };
        });
        return this.workspace;
    }

    private async removeDetachedProjects(workspace: Promise<WorkspaceFolders>): Promise<void> {
        const current = await workspace;
        const removed: [string, ProjectChange][] = [];
        for (const [root, change] of this.projects) {
            if (includesProject(root, current)) continue;
            this.projects.delete(root);
            this.forgetInventory(change);
            removed.push([root, { root: change.root, diagnostics: [], needsImport: false }]);
        }
        if (!removed.length) return;
        await this.updateDocuments(removed.map(([root]) => root));
        for (const [, change] of removed) this.changeEmitter.fire(change);
    }

    private async applyChange(change: ProjectChange): Promise<void> {
        const uri = vscode.Uri.parse(change.root);
        if (uri.scheme !== "file") return;
        const root = await canonical(uri.fsPath);
        if (!includesProject(root, await this.workspace)) return;
        const record = this.projects.get(root);
        const previous = record?.project?.workspace ?? record?.presentation?.workspace;
        const incoming = change.project?.workspace ?? change.presentation?.workspace;
        if (previous && incoming && previous.id === incoming.id && previous.revision > incoming.revision) return;
        if (record && isDeepStrictEqual(record, change)) return;
        if (record && previous?.id !== incoming?.id) this.forgetInventory(record);
        if (!incoming && change.diagnostics.length === 0) {
            if (!this.projects.delete(root)) return;
        } else {
            this.projects.set(root, change);
        }
        for (const diagnostic of change.diagnostics) this.output.warn(`${diagnostic.code} ${diagnostic.message}`);
        await this.updateDocuments([root]);
        this.changeEmitter.fire(change);
    }

    private async applyInventoryChange(change: WorkspaceInventoryChange): Promise<void> {
        const address = vscode.Uri.parse(change.workspace.root);
        if (address.scheme !== "file") return;
        const root = await canonical(address.fsPath);
        const current = this.projects.get(root);
        const workspace = current?.project?.workspace ?? current?.presentation?.workspace;
        if (!workspace || !isDeepStrictEqual(workspace, change.workspace) || !includesProject(root, await this.workspace)) return;
        if (change.sequence <= (this.inventorySequences.get(workspace.id) ?? 0)) return;
        this.inventorySequences.set(workspace.id, change.sequence);
        this.inventoryEmitter.fire(change);
    }

    private forgetInventory(change: ProjectChange): void {
        const workspace = change.project?.workspace ?? change.presentation?.workspace;
        if (workspace) this.inventorySequences.delete(workspace.id);
    }

    private async updateDocuments(roots?: readonly string[]): Promise<void> {
        for (const document of vscode.workspace.textDocuments) await this.updateDocument(document, roots);
    }

    private async updateDocument(document: vscode.TextDocument, roots?: readonly string[]): Promise<void> {
        if (document.uri.scheme !== "file" || !document.uri.path.endsWith(".sarga") ||
            !managedLanguages.has(document.languageId)) return;
        const path = await canonical(document.uri.fsPath);
        if ((roots && !roots.some(root => contains(root, path))) || !managedLanguages.has(document.languageId)) return;
        const project = this.nearestProject(path, await this.workspace);
        await this.selectDialect(document, project?.project?.dialect);
    }
}

interface WorkspaceFolders {
    readonly paths: ReadonlyMap<string, string>;
    readonly detached: ReadonlySet<string>;
}

function includesProject(root: string, workspace: WorkspaceFolders): boolean {
    return ![...workspace.detached].some(folder => contains(folder, root)) ||
        [...workspace.paths.values()].some(folder => contains(folder, root));
}

function contains(root: string, path: string): boolean {
    const suffix = relative(root, path);
    return suffix !== ".." && !suffix.startsWith(`..${sep}`) && !isAbsolute(suffix);
}

async function canonical(path: string): Promise<string> {
    try {
        return await realpath(path);
    } catch {
        try {
            const parent = dirname(path);
            return resolve(await realpath(parent), relative(parent, path));
        } catch {
            return resolve(path);
        }
    }
}

/** Uses the backend's module directories, including modules that declare no targets. */
export function projectModuleRoots(project: ProjectSnapshot): ReadonlyMap<string, string> {
    const roots = new Map([[":", project.workspace.root], ...Object.entries(project.declaredModules ?? {})]);
    for (const { ref } of project.targets) {
        if (ref.moduleRoot && !roots.has(ref.module)) roots.set(ref.module, ref.moduleRoot);
    }
    return roots;
}

export async function owningProjectModule(resource: vscode.Uri, roots: ReadonlyMap<string, string>): Promise<string | undefined> {
    if (resource.scheme !== "file") return undefined;
    const path = await canonical(resource.fsPath);
    let owner: { module: string; depth: number } | undefined;
    for (const [module, uri] of roots) {
        if (module === ":") continue;
        const root = vscode.Uri.parse(uri).fsPath;
        if (contains(root, path) && (!owner || root.length > owner.depth)) owner = { module, depth: root.length };
    }
    return owner?.module;
}
