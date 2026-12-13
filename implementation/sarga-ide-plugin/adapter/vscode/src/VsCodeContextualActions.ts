import { createHash } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type {
    ActionContextResult, ActionContextScope, ActionContextSelection, ActionContextSubject, ActionSource,
    ContextualAction, ContextualActionCandidate,
} from "./ActionContextProtocol";
import { isCurrentActionSource } from "./ActionSourceSelection";
import type { Diagnostic, RunRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";
import { ProjectTreeItem } from "./VsCodeProjectTree";
import { projectModuleRoots } from "./VsCodeSourceFeatures";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";
import { resolveDependenciesAction } from "./VsCodeActionPreparation";
import type { VsCodeActionPreparation } from "./VsCodeActionPreparation";
import { isSourceEditorAction } from "./VsCodeSourceActions";

export interface ContextualActionInvocation {
    readonly selection: ActionContextSelection;
    readonly scope: ActionContextScope;
    readonly action: ContextualAction;
    readonly candidate?: ContextualActionCandidate;
}

export type ContextualActionHandler = (invocation: ContextualActionInvocation) => Promise<void>;

/** Resolves only the clicked resource or the captured editor range, then refreshes the exact choice before dispatch. */
export class VsCodeContextualActions implements vscode.Disposable {
    private active?: vscode.CancellationTokenSource;

    constructor(
        private readonly source: Pick<VsCodeSourceFeatures, "projectFor" | "onProjectChanged">,
        private readonly requests: Pick<SargaRequests, "read" | "command">,
        private readonly handlers: ReadonlyMap<string, ContextualActionHandler>,
        private readonly activeDebugRun: () => RunRef | undefined,
        private readonly pickOperation: () => Promise<string | undefined>,
        private readonly preparation: Pick<VsCodeActionPreparation, "prepare">,
    ) {}

    bind(): vscode.Disposable[] {
        return [
            this.requests.command("sarga.actions", location => this.open(location, "editor")),
            this.requests.command("sarga.resourceActions", location => this.open(location, "resource")),
            this.requests.command("sarga.pipelineSourceActions", location => this.openPipelineSource(location)),
            this.requests.command("sarga.debugActions", () => this.open(undefined, "debug")),
            this.requests.command("sarga.operationActions", async () => {
                const selected = await this.pickOperation();
                if (selected) await this.open(selected, "operation");
            }),
            this.requests.command("sarga.sidebar.build", location => this.open(location, "resource", undefined, "build.target")),
            this.requests.command("sarga.sidebar.viewPipeline", location => this.open(location, "resource", undefined, "pipeline.view")),
            this.requests.command("sarga.sidebar.runPipeline", location => this.open(location, "resource", undefined, "pipeline.run")),
            this.requests.command("sarga.sidebar.inspectItem", location => this.open(location, "resource", undefined,
                location instanceof ProjectTreeItem && location.selection.section === "assets" ? "asset.inspect" : "results.inspect")),
            this.requests.command("sarga.sidebar.openBoard", location => this.open(location, "resource", undefined, "storyboard.open")),
            this.requests.command("sarga.sidebar.runTests", location => {
                const subject = location instanceof ProjectTreeItem ? location.selection.entry?.actionSubject : undefined;
                const suite = subject && "workflow" in subject && "test" in subject.workflow && subject.workflow.test.suite;
                return this.open(location, "resource", undefined, suite ? "test.run-suite" : "test.run-case");
            }),
            this.requests.command("sarga.sidebar.stop", location => this.open(location, "resource", undefined, "run.stop")),
            this.requests.command("sarga.sidebar.observe", location => this.open(location, "resource", undefined, "run.inspect")),
            this.requests.command("sarga.sidebar.runResults", location => this.open(location, "resource", undefined, "run.results")),
            this.requests.command("sarga.sidebar.runTarget", location => this.open(location, "resource", undefined, "game.run")),
            this.requests.command("sarga.sidebar.debugTarget", location => this.open(location, "resource", undefined, "game.debug")),
            this.requests.command("sarga.sidebar.results", location => this.open(location, "resource", undefined, "results.project")),
            this.requests.command("sarga.sidebar.newModule", location => this.open(location, "resource", undefined, "project.add-module")),
            this.requests.command("sarga.sidebar.newSubmodule", location => this.open(location, "resource", undefined, "project.add-submodule")),
            this.requests.command("sarga.sidebar.inspectTarget", async location => { await vscode.commands.executeCommand("sarga.inspectTarget", location); }),
            this.requests.command("sarga.sidebar.newProject", async location => { await vscode.commands.executeCommand("sarga.newProject", location); }),
            this.requests.command("sarga.file.results", location =>
                this.open(location instanceof vscode.Uri ? location : vscode.window.activeTextEditor?.document.uri,
                    "resource", undefined, "results.source")),
            this.requests.command("sarga.file.build", location =>
                this.open(location instanceof vscode.Uri ? location : vscode.window.activeTextEditor?.document.uri,
                    "resource", undefined, "build.owning-target")),
            this.requests.command("sarga.file.viewDefinition", location => this.openPipelineSource(location, "pipeline.open-definition")),
            this.requests.command("sarga.file.validateDefinition", location => this.openPipelineSource(location, "pipeline.validate")),
        ];
    }

    dispose(): void {
        this.active?.cancel();
    }

    openSelection(selection: ActionContextSelection): Promise<void> {
        return this.open(undefined, "workflow", selection);
    }

    private async openPipelineSource(location: unknown, actionId?: string): Promise<void> {
        const editor = vscode.window.activeTextEditor;
        const uri = location instanceof vscode.Uri ? location : editor?.document.uri;
        if (!uri || uri.scheme !== "file" || uri.authority || !/\.(?:sarga|ya?ml)$/iu.test(uri.path)) {
            throw new Error("Select a saved Sarga or YAML pipeline definition.");
        }
        const opened = vscode.workspace.textDocuments.find(document => document.uri.toString() === uri.toString());
        if (opened?.isDirty) throw new Error("Save the pipeline definition before opening its actions.");
        const document = await vscode.workspace.fs.readFile(uri);
        const source = { uri: uri.toString(), contentDigest: createHash("sha256").update(document).digest("hex") };
        await this.open(undefined, "workflow", { subject: { workflow: { pipelineSource: source } } }, actionId);
    }

    private async open(location: unknown, origin: "editor" | "resource" | "debug" | "operation" | "workflow",
        selection?: ActionContextSelection, actionId?: string): Promise<void> {
        if (origin === "resource" && !(location instanceof ProjectTreeItem) && !(location instanceof vscode.Uri)) return;
        this.active?.cancel();
        const cancellation = new vscode.CancellationTokenSource();
        this.active = cancellation;
        const editor = origin === "editor" ? vscode.window.activeTextEditor : undefined;
        const uri = location instanceof vscode.Uri ? location : editor?.document.uri.scheme === "file" ? editor.document.uri : undefined;
        const captured = editor && uri?.toString() === editor.document.uri.toString() ? sourceSelection(editor) : undefined;
        const debugRun = origin === "debug" ? this.activeDebugRun() : undefined;
        const unchanged = () => {
            if (debugRun) return isDeepStrictEqual(this.activeDebugRun(), debugRun);
            return isCurrentActionSource(captured, sourceSelection(vscode.window.activeTextEditor));
        };
        let selected = selection;
        let dispatch: (() => Promise<void>) | undefined;
        const cancelIfChanged = () => { if (!unchanged()) cancellation.cancel(); };
        const subscriptions = [
            vscode.window.onDidChangeActiveTextEditor(cancelIfChanged),
            vscode.window.onDidChangeTextEditorSelection(cancelIfChanged),
            vscode.workspace.onDidChangeTextDocument(cancelIfChanged),
            vscode.debug.onDidChangeActiveDebugSession(cancelIfChanged),
            this.source.onProjectChanged(change => {
                const expected = selected?.workspace;
                const current = change.project?.workspace ?? change.presentation?.workspace;
                if (expected?.root === change.root && !isDeepStrictEqual(expected, current)) cancellation.cancel();
            }),
        ];
        try {
            if (origin === "operation" && typeof location === "string") {
                selected = { subject: { workflow: { operationId: location } } };
            } else if (origin === "debug") {
                selected = debugRun && { workspace: debugRun.build.target?.workspace, subject: { workflow: { run: debugRun } } };
            } else if (origin !== "workflow") {
                selected = await this.selection(location, uri, captured);
            }
            if (!selected || !unchanged() || cancellation.token.isCancellationRequested) return;
            dispatch = await this.choose(selected, cancellation.token, unchanged, actionId);
        } catch (failure) {
            if (!cancellation.token.isCancellationRequested) throw failure;
        } finally {
            subscriptions.forEach(subscription => subscription.dispose());
            if (this.active === cancellation) this.active = undefined;
            cancellation.dispose();
        }
        await dispatch?.();
    }

    private async selection(
        location: unknown, uri: vscode.Uri | undefined, source?: ActionSource,
    ): Promise<ActionContextSelection | undefined> {
        if (location instanceof ProjectTreeItem) return this.treeSelection(location);
        const resource = uri ?? (await vscode.window.showWorkspaceFolderPick())?.uri;
        if (resource?.scheme !== "file") return undefined;
        const owner = await this.source.projectFor(resource);
        const workspace = owner?.project?.workspace ?? owner?.presentation?.workspace;
        const subject: ActionContextSubject = source ? { source } : { resource: resource.toString() };
        return { workspace, subject };
    }

    private async treeSelection(location: ProjectTreeItem): Promise<ActionContextSelection | undefined> {
        const { target, entry, root, module } = location.selection;
        if (entry?.actionSubject) return { workspace: target?.workspace, subject: entry.actionSubject };
        if (entry) return undefined;
        if (target) return { workspace: target.workspace, subject: { target } };
        const owner = await this.source.projectFor(vscode.Uri.parse(root));
        const project = owner?.project;
        const workspace = project?.workspace ?? owner?.presentation?.workspace;
        if (owner?.root !== root || !workspace) throw new Error("Select the current Sarga project.");
        const resource = module === undefined ? root : project && projectModuleRoots(project).get(module);
        if (!resource) throw new Error("The selected Sarga module is no longer available.");
        return { workspace, subject: { resource } };
    }

    private async choose(selection: ActionContextSelection, token: vscode.CancellationToken,
        unchanged: () => boolean, actionId?: string): Promise<(() => Promise<void>) | undefined> {
        const initial = await this.read(selection, token);
        if (token.isCancellationRequested || !unchanged()) return;
        const applicable = initial.actions.filter(action => action.id === resolveDependenciesAction || this.handlers.has(action.id));
        if (!applicable.length) {
            void vscode.window.showInformationMessage("No Sarga actions apply to this selection.");
            return;
        }
        const selected = actionId ? applicable.find(action => action.id === actionId) :
            (await vscode.window.showQuickPick(applicable.map(action => ({
                ...choiceLabel(action.label, action.diagnostic), action,
            })), { title: "Sarga Actions", matchOnDetail: true }, token))?.action;
        if (!selected) {
            if (actionId) void vscode.window.showInformationMessage("This action is unavailable for the selected item.");
            return;
        }

        const options = candidatesAtScope(selected, initial.scope, selection.subject);
        if (isSourceEditorAction(selected.id) && !options.length && !selected.diagnostic) {
            void vscode.window.showInformationMessage("Select the active Sarga target for this document before using its editing actions.");
            return;
        }
        const candidate = options.length > 1
            ? (await vscode.window.showQuickPick(options.map(choice => ({
                ...candidateLabel(choice), candidate: choice,
            })), { title: selected.label, matchOnDetail: true }, token))?.candidate
            : options[0];
        if ((options.length > 0 && !candidate) || token.isCancellationRequested || !unchanged()) return;

        const refreshed = await this.read(selection, token);
        if (token.isCancellationRequested || !unchanged()) return;
        const action = refreshed.actions.find(item => item.id === selected.id);
        if (!action || !isDeepStrictEqual(initial.scope, refreshed.scope)) {
            showChangedSelection();
            return;
        }
        if (action.diagnostic) {
            showDiagnostic(action.diagnostic);
            return;
        }
        const currentChoices = candidatesAtScope(action, refreshed.scope, selection.subject);
        const freshCandidate = candidate && currentChoices.find(item =>
            isDeepStrictEqual(candidateIdentity(item), candidateIdentity(candidate)));
        if (freshCandidate?.diagnostic) {
            showDiagnostic(freshCandidate.diagnostic);
            return;
        }
        if (selected.diagnostic || candidate?.diagnostic ||
            (candidate ? !freshCandidate : currentChoices.length > 0)) {
            showChangedSelection();
            return;
        }
        return async () => {
            const invocation = await this.preparation.prepare({ selection, scope: refreshed.scope, action, candidate: freshCandidate });
            if (invocation) await this.handlers.get(invocation.action.id)?.(invocation);
        };
    }

    private read(selection: ActionContextSelection, token: vscode.CancellationToken): Promise<ActionContextResult> {
        return this.requests.read<ActionContextResult>("sarga/actions/context", selection, token);
    }
}

function candidatesAtScope(action: ContextualAction, scope: ActionContextScope,
    subject: ActionContextSubject): readonly ContextualActionCandidate[] {
    if (action.diagnostic) return [];
    if ((action.id === "results.project" || action.id === "storyboard.gallery" &&
        !action.candidates.some(candidate => candidate.workflow?.presentationWorkspace)) &&
        "resource" in subject && scope.workspace?.root === scope.resource) return [];
    if (!isSourceEditorAction(action.id) || action.candidates.length <= 1) return action.candidates;
    return action.candidates.filter(choice => isDeepStrictEqual(choice.target, scope.preferredTarget));
}

function sourceSelection(editor?: vscode.TextEditor): ActionSource | undefined {
    if (!editor || editor.document.uri.scheme !== "file" || !editor.document.uri.path.toLowerCase().endsWith(".sarga")) {
        return undefined;
    }
    const { document, selection } = editor;
    return {
        uri: document.uri.toString(), version: document.version,
        range: { start: document.offsetAt(selection.start), end: document.offsetAt(selection.end) },
    };
}

function candidateLabel(choice: ContextualActionCandidate): vscode.QuickPickItem {
    const target = choice.target && `${choice.target.module} · ${choice.target.target}`;
    return {
        label: choice.label, description: [target, choice.role, choice.destination?.id].filter(Boolean).join(" · "),
        detail: choice.diagnostic?.message,
    };
}

function choiceLabel(label: string, diagnostic?: Diagnostic): vscode.QuickPickItem {
    return { label, description: diagnostic && "Unavailable", detail: diagnostic?.message };
}

function showChangedSelection(): void {
    void vscode.window.showWarningMessage("The Sarga selection changed. Open Sarga Actions again.");
}

function showDiagnostic(diagnostic: Diagnostic): void {
    void vscode.window.showWarningMessage(`${diagnostic.code}: ${diagnostic.message}`);
}

function candidateIdentity(candidate: ContextualActionCandidate): object {
    const { diagnostic, workflow, ...selection } = candidate;
    if (!workflow?.run && !workflow?.active) return { ...selection, workflow };
    const { active, runtime, logUris, artefacts, runResults, ...subject } = workflow;
    return {
        ...selection,
        workflow: { ...subject, active: active && { id: active.id, workspace: active.workspace } },
    };
}
