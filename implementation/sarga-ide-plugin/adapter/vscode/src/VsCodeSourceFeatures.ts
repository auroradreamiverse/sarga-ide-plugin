import { realpath } from "node:fs/promises";
import { dirname, isAbsolute, relative, resolve, sep } from "node:path";
import * as vscode from "vscode";
import { LanguageClient, TransportKind } from "vscode-languageclient/node";
import { serverCommand } from "./PackagedServers";
import { ProjectChange, ProjectSnapshot, SourceDialect, WorkflowReply } from "./SargaProtocol";

const languageIds = { KOTLIN: "sarga-kotlin", JAVA: "sarga-java" } as const;
const baseLanguage = "sarga";
const managedLanguages = new Set([baseLanguage, ...Object.values(languageIds)]);

export class VsCodeSourceFeatures {
    readonly client: LanguageClient;
    private readonly subscriptions: vscode.Disposable[] = [];
    private readonly projects = new Map<string, ProjectChange>();
    private readonly changeEmitter = new vscode.EventEmitter<ProjectChange>();
    private serial = Promise.resolve();
    private stopped = false;

    readonly onProjectChanged = this.changeEmitter.event;

    constructor(context: vscode.ExtensionContext, private readonly output: vscode.LogOutputChannel) {
        const executable = serverCommand(context, "language-server");
        this.client = new LanguageClient("sarga", "Sarga",
            { ...executable, transport: TransportKind.stdio },
            {
                documentSelector: [...managedLanguages].map(language => ({ language, scheme: "file", pattern: "**/*.sarga" })),
                outputChannel: output,
            },
        );
    }

    async start(): Promise<void> {
        this.subscriptions.push(
            this.client.onNotification("sarga/projectChanged", (change: ProjectChange) =>
                this.enqueue(() => this.applyChange(change))),
            vscode.workspace.onDidOpenTextDocument(document => this.enqueue(() => this.updateDocument(document))),
        );
        await this.client.start();
        await this.enqueue(async () => {
            for (const document of vscode.workspace.textDocuments) await this.updateDocument(document);
        });
    }

    async projectFor(resource: vscode.Uri): Promise<ProjectChange | undefined> {
        if (resource.scheme !== "file") return undefined;
        const document = await canonical(resource.fsPath);
        let best: { root: string; change: ProjectChange } | undefined;
        for (const [root, change] of this.projects) {
            const path = relative(root, document);
            if (path === ".." || path.startsWith(`..${sep}`) || isAbsolute(path)) continue;
            if (!best || root.length > best.root.length) best = { root, change };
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
        this.projects.clear();
    }

    private enqueue(change: () => Promise<void>): Promise<void> {
        this.serial = this.serial.then(async () => {
            if (!this.stopped) await change();
        }).catch((failure: unknown) => this.output.error(String(failure)));
        return this.serial;
    }

    private async applyChange(change: ProjectChange): Promise<void> {
        const root = await canonical(vscode.Uri.parse(change.root).fsPath);
        if (!change.project && change.diagnostics.length === 0) this.projects.delete(root);
        else this.projects.set(root, change);
        for (const diagnostic of change.diagnostics) this.output.warn(`${diagnostic.code} ${diagnostic.message}`);
        for (const document of vscode.workspace.textDocuments) await this.updateDocument(document);
        this.changeEmitter.fire(change);
    }

    private async updateDocument(document: vscode.TextDocument): Promise<void> {
        if (document.uri.scheme !== "file" || !document.uri.path.endsWith(".sarga") ||
            !managedLanguages.has(document.languageId)) return;
        const project = await this.projectFor(document.uri);
        await this.selectDialect(document, project?.project?.dialect);
    }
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
