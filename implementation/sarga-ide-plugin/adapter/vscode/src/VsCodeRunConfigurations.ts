import { randomUUID } from "node:crypto";
import * as vscode from "vscode";
import type { ActionContextResult, ActionContextSelection } from "./ActionContextProtocol";
import type { VsCodeActionPreparation } from "./VsCodeActionPreparation";
import type { PreparedEntryLaunch, VsCodeRunDebugViews } from "./VsCodeRunDebugViews";
import type { SargaRequests } from "./SargaRequests";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";
import { parseRunArguments, pinRunSource, restoreRunRange, runEntries, sameRunEntry, sourceDigest } from "./RunEntrySelections";
import type { EntryMode, OfferedRunEntry, RunEntryReference, SavedRunConfiguration } from "./RunEntrySelections";

const storageKey = "sarga.savedRunConfigurations";
const temporaryKey = "sargaTemporaryEntry";
const savedKey = "sargaSavedConfiguration";

interface RunEntryChoice {
    readonly mode: EntryMode;
    readonly offered: OfferedRunEntry;
}

interface NativeEntry {
    readonly mode: EntryMode;
    readonly reference: RunEntryReference;
}

/** Binds native Run and Debug choices to current Sarga entries and stores reusable selections in workspace state. */
export class VsCodeRunConfigurations implements vscode.DebugConfigurationProvider {
    private readonly temporary = new Map<string, NativeEntry>();

    constructor(
        private readonly state: vscode.Memento,
        private readonly requests: Pick<SargaRequests, "read" | "command">,
        private readonly source: Pick<VsCodeSourceFeatures, "projectFor">,
        private readonly preparation: Pick<VsCodeActionPreparation, "prepare">,
        private readonly execution: Pick<VsCodeRunDebugViews, "prepareEntry" | "launchEntry" | "reviewedDebugConfiguration" | "pickDebugStartup">,
    ) {}

    bind(): vscode.Disposable[] {
        return [
            vscode.debug.registerDebugConfigurationProvider("sarga", this, vscode.DebugConfigurationProviderTriggerKind.Dynamic),
            vscode.workspace.onDidCloseTextDocument(document => {
                const uri = document.uri.toString();
                for (const [id, entry] of this.temporary) {
                    if (entry.reference.source?.uri === uri) this.temporary.delete(id);
                }
            }),
            vscode.workspace.onDidChangeWorkspaceFolders(() => {
                for (const [id, entry] of this.temporary) {
                    if (!this.belongsToFolder(entry.reference)) this.temporary.delete(id);
                }
            }),
            this.requests.command("sarga.runEntry", location => this.runSource("run", location)),
            this.requests.command("sarga.debugEntry", location => this.runSource("debug", location)),
            this.requests.command("sarga.file.run", location => this.runSource("run", location ?? vscode.window.activeTextEditor?.document.uri)),
            this.requests.command("sarga.file.debug", location => this.runSource("debug", location ?? vscode.window.activeTextEditor?.document.uri)),
            this.requests.command("sarga.saveRunConfiguration", () => this.save()),
            this.requests.command("sarga.runSavedConfiguration", () => this.openSaved()),
        ];
    }

    async provideDebugConfigurations(folder: vscode.WorkspaceFolder | undefined,
        token?: vscode.CancellationToken): Promise<vscode.DebugConfiguration[]> {
        if (!vscode.workspace.isTrusted) return [];
        const saved = this.saved().filter(item => this.belongsToFolder(item.entry, folder));
        const offered = await this.currentEntries(folder, token);
        if (token?.isCancellationRequested) return [];
        return [
            ...saved.map(item => this.nativeConfiguration(item.name, savedKey, item.id)),
            ...offered.map(({ mode, offered }) => {
                const reference = offered.reference;
                const id = sourceDigest(JSON.stringify([mode, reference]));
                this.temporary.set(id, { mode, reference });
                return this.nativeConfiguration(entryLabel(mode, reference), temporaryKey, id);
            }),
        ];
    }

    resolveDebugConfiguration(folder: vscode.WorkspaceFolder | undefined, configuration: vscode.DebugConfiguration,
        token?: vscode.CancellationToken): vscode.DebugConfiguration | undefined {
        if (token?.isCancellationRequested) return undefined;
        if (!vscode.workspace.isTrusted) {
            void vscode.window.showWarningMessage("Trust the workspace before running or debugging a Sarga entry.");
            return undefined;
        }
        const reviewed = this.execution.reviewedDebugConfiguration(configuration);
        if (reviewed) return reviewed;
        if (configuration.sargaApproval !== undefined || configuration.sarga !== undefined) {
            void vscode.window.showErrorMessage("Start debugging from a reviewed Sarga Run and Debug selection.");
            return undefined;
        }
        const savedId: unknown = configuration[savedKey];
        const temporaryId: unknown = configuration[temporaryKey];
        const noDebug = configuration.noDebug === true;
        if (typeof savedId === "string") {
            const saved = this.saved().find(item => item.id === savedId);
            this.startFromNative(saved && this.belongsToFolder(saved.entry, folder)
                ? this.launchSaved(saved, noDebug ? "run" : saved.mode)
                : Promise.reject(new Error("Select a saved Sarga run configuration in its owning workspace.")));
        } else if (typeof temporaryId === "string") {
            const entry = this.temporary.get(temporaryId);
            this.startFromNative(entry && this.belongsToFolder(entry.reference, folder)
                ? this.launchTemporary(entry, noDebug ? "run" : entry.mode)
                : Promise.reject(new Error("The temporary Sarga entry expired. Select it from Run and Debug again.")));
        } else {
            this.startFromNative(this.chooseAndLaunch(noDebug ? "run" : "debug", folder));
        }
        return undefined;
    }

    private startFromNative(operation: Promise<void>): void {
        void operation.catch((error: unknown) => {
            if (!(error instanceof vscode.CancellationError)) {
                void vscode.window.showErrorMessage(error instanceof Error ? error.message : String(error));
            }
        });
    }

    private async chooseAndLaunch(mode: EntryMode, folder?: vscode.WorkspaceFolder): Promise<void> {
        requireTrust();
        const choice = await this.pickCurrent(mode, folder);
        if (choice) await this.launchTemporary({ mode: choice.mode, reference: choice.offered.reference }, mode);
    }

    private async runSource(mode: EntryMode, location: unknown): Promise<void> {
        if (!(location instanceof vscode.Uri)) return this.chooseAndLaunch(mode);
        requireTrust();
        if (location.scheme !== "file" || location.authority || !location.path.toLowerCase().endsWith(".sarga")) {
            throw new Error("Select a local Sarga source file.");
        }
        if (location.toString() === vscode.window.activeTextEditor?.document.uri.toString()) return this.chooseAndLaunch(mode);
        const document = await vscode.workspace.openTextDocument(location);
        if (document.isDirty) throw new Error("Save the Sarga source before running or debugging this entry.");
        const owner = (await this.source.projectFor(location))?.project;
        if (!owner) throw new Error("Open the project that owns the selected Sarga source.");
        const selection: ActionContextSelection = { workspace: owner.workspace, subject: { resource: location.toString() } };
        const context = await this.requests.read<ActionContextResult>("sarga/actions/context", selection);
        const source = context.scope.source;
        const sourceText = document.getText();
        const offered = source && source.uri === location.toString()
            ? runEntries(context, selection, mode).map(entry => {
                const candidate = entry.invocation.candidate;
                const location = candidate?.nativeEntryLocation ?? candidate?.sourceEntry?.declaration;
                const range = location ? { start: location.range.start, end: location.range.start } : source.range;
                return { mode, offered: { ...entry,
                    reference: { ...entry.reference, source: pinRunSource(source.uri, sourceText, range) } } };
            }) : [];
        const choice = await this.pickEntry(offered, mode);
        if (choice) await this.launchTemporary({ mode, reference: choice.offered.reference }, mode);
    }

    private async launchTemporary(entry: NativeEntry, mode: EntryMode): Promise<void> {
        const offered = await this.resolve(entry.reference, mode);
        const prepared = await this.prepare(offered, mode);
        if (!prepared) return;
        const arguments_ = await this.argumentsFor(prepared);
        if (arguments_ !== undefined) await this.execution.launchEntry(prepared, mode === "debug", arguments_);
    }

    private async save(): Promise<void> {
        requireTrust();
        const choice = await this.pickCurrent();
        if (!choice) return;
        const { mode } = choice;
        const current = await this.resolve(choice.offered.reference, mode);
        const prepared = await this.prepare(current, mode, undefined, true);
        if (!prepared) return;
        const arguments_ = await this.argumentsFor(prepared);
        if (!arguments_) return;
        const debugStartup = mode === "debug" ? (await this.execution.pickDebugStartup())?.action : undefined;
        if (mode === "debug" && !debugStartup) return;
        const name = (await vscode.window.showInputBox({
            title: "Save Sarga Run Configuration",
            value: entryLabel(mode, current.reference),
            validateInput: value => value.trim() ? undefined : "Enter a configuration name.",
        }))?.trim();
        if (!name) return;
        const saved = this.saved();
        const existing = saved.find(item => item.name === name && item.entry.root === current.reference.root);
        if (existing && await vscode.window.showWarningMessage(`Replace Sarga configuration “${name}”?`,
            { modal: true }, "Replace") !== "Replace") return;
        const latest = await this.resolve(current.reference, mode);
        const binding = await this.execution.prepareEntry(latest.invocation, mode === "debug", {
            role: prepared.inputs.role, destinationId: prepared.destination.id,
        });
        const reviewed = revisions(current, prepared);
        if (!binding || Object.entries(revisions(latest, binding)).some(([key, value]) => reviewed[key] !== value)) {
            throw new Error("The Sarga entry or its build and destination changed while saving. Review the current selection again.");
        }
        const record: SavedRunConfiguration = {
            version: 1, id: existing?.id ?? randomUUID(), name, mode,
            entry: { ...latest.reference, role: binding.inputs.role, action: binding.action.id, variant: binding.action.variant },
            destinationId: binding.destination.id, debugStartup, arguments: arguments_, revisions: reviewed,
        };
        const currentRecords = this.saved();
        const currentName = currentRecords.find(item => item.name === name && item.entry.root === record.entry.root);
        if (currentName?.id !== existing?.id) throw new Error("The named Sarga configuration changed. Review it again before replacing it.");
        await this.state.update(storageKey, [...currentRecords.filter(item => item.id !== record.id), record]);
        void vscode.window.showInformationMessage(`Saved Sarga configuration “${name}”.`);
    }

    private async openSaved(): Promise<void> {
        requireTrust();
        const saved = this.saved();
        if (!saved.length) {
            void vscode.window.showInformationMessage("Save a Sarga run configuration to see it here.");
            return;
        }
        const selected = await vscode.window.showQuickPick(saved.map(record => ({
            label: record.name,
            description: `${record.mode} · ${record.entry.entry} · ${record.entry.role} · ${record.destinationId}`,
            detail: `${record.entry.module} · ${record.entry.target} · ${vscode.Uri.parse(record.entry.root).fsPath}`,
            record,
        })), { title: "Saved Sarga Run Configurations" });
        if (selected) await this.launchSaved(selected.record, selected.record.mode);
    }

    private async launchSaved(saved: SavedRunConfiguration, mode: EntryMode): Promise<void> {
        requireTrust();
        const offered = await this.resolve(saved.entry, mode);
        const prepared = await this.prepare(offered, mode, saved);
        if (!prepared) return;
        if (saved.arguments.length && !prepared.destination.acceptsArguments) {
            throw new Error("This destination no longer accepts the saved launch arguments. Save a configuration with the current options.");
        }
        const current = revisions(offered, prepared);
        const changed = Object.keys(current).filter(field => current[field] !== saved.revisions[field]);
        if (changed.length) {
            const detail = [
                ...changed.map(field => `${field} changed`),
                `${prepared.target.module} · ${prepared.target.target} · ${prepared.inputs.entry} · ${prepared.inputs.role}`,
                `${prepared.destination.id} · ${prepared.action.variant}`,
            ].join("\n");
            if (await vscode.window.showWarningMessage(`Review changes to “${saved.name}”?`, { modal: true, detail },
                "Continue") !== "Continue") return;
        }
        await this.execution.launchEntry(prepared, mode === "debug", saved.arguments, saved.debugStartup);
    }

    private async prepare(offered: OfferedRunEntry, mode: EntryMode, saved?: SavedRunConfiguration, chooseDestination = false) {
        const invocation = await this.preparation.prepare(offered.invocation);
        if (!invocation) return undefined;
        const prepared = await this.execution.prepareEntry(invocation, mode === "debug", {
            role: saved?.entry.role, destinationId: saved?.destinationId, chooseDestination,
        });
        if (saved && prepared &&
            (prepared.action.id !== saved.entry.action || prepared.action.variant !== saved.entry.variant)) {
            throw new Error("The saved build action or variant is no longer available for this entry and destination.");
        }
        return prepared;
    }

    private async pickCurrent(mode?: EntryMode, folder?: vscode.WorkspaceFolder): Promise<RunEntryChoice | undefined> {
        let offered = await this.currentEntries(folder);
        if (!offered.length && !folder && !vscode.window.activeTextEditor && (vscode.workspace.workspaceFolders?.length ?? 0) > 1) {
            const selected = await vscode.window.showWorkspaceFolderPick();
            if (!selected) return undefined;
            offered = await this.currentEntries(selected);
        }
        return this.pickEntry(offered, mode);
    }

    private async pickEntry(choices: RunEntryChoice[], mode?: EntryMode): Promise<RunEntryChoice | undefined> {
        const offered = choices.filter(entry => !mode || entry.mode === mode);
        if (!offered.length) {
            void vscode.window.showInformationMessage("Select a runnable Sarga entry or an eligible game target.");
            return undefined;
        }
        if (offered.length === 1 && mode) return offered[0];
        return (await vscode.window.showQuickPick(offered.map(choice => ({
            label: entryLabel(choice.mode, choice.offered.reference), choice,
        })), { title: "Sarga Run and Debug Entry" }))?.choice;
    }

    private async currentEntries(folder?: vscode.WorkspaceFolder, token?: vscode.CancellationToken): Promise<RunEntryChoice[]> {
        const editor = vscode.window.activeTextEditor;
        const editorUri = editor?.document.uri.scheme === "file" ? editor.document.uri : undefined;
        const inFolder = editorUri && (!folder || vscode.workspace.getWorkspaceFolder(editorUri)?.uri.toString() === folder.uri.toString());
        const root = inFolder ? editorUri : folder?.uri ?? (vscode.workspace.workspaceFolders?.length === 1
            ? vscode.workspace.workspaceFolders[0].uri : undefined);
        if (!root || token?.isCancellationRequested) return [];
        const project = (await this.source.projectFor(root))?.project;
        if (!project || token?.isCancellationRequested) return [];
        const document = editor && editorUri === root && root.path.toLowerCase().endsWith(".sarga") ? editor.document : undefined;
        const range = document && editor && {
            start: document.offsetAt(editor.selection.start), end: document.offsetAt(editor.selection.end),
        };
        const target = project.active ?? (project.targets.length === 1 ? project.targets[0].ref : undefined);
        const source = document && range ? pinRunSource(document.uri.toString(), document.getText(), range) : undefined;
        const selection: ActionContextSelection = {
            workspace: project.workspace,
            subject: document && range
                ? { source: { uri: document.uri.toString(), version: document.version, range } }
                : target ? { target } : { resource: project.workspace.root },
        };
        const context = await this.requests.read<ActionContextResult>("sarga/actions/context", selection, token);
        if (token?.isCancellationRequested) return [];
        return (["run", "debug"] as const).flatMap(mode => runEntries(context, selection, mode, source).map(offered => ({ mode, offered })));
    }

    private async resolve(reference: RunEntryReference, mode: EntryMode): Promise<OfferedRunEntry> {
        const owner = vscode.Uri.parse(reference.root);
        if (owner.scheme !== "file" || !vscode.workspace.getWorkspaceFolder(owner)) {
            throw new Error("Open the workspace that owns this Sarga configuration.");
        }
        const project = (await this.source.projectFor(owner))?.project;
        const target = project?.targets.find(({ ref }) => ref.module === reference.module && ref.target === reference.target)?.ref;
        if (!target || target.workspace.root !== reference.root) throw new Error("The saved Sarga target is no longer available.");
        let selection: ActionContextSelection = { workspace: target.workspace, subject: { target } };
        let source = reference.source;
        if (source) {
            const uri = vscode.Uri.parse(source.uri);
            const currentOwner = (await this.source.projectFor(uri))?.project?.workspace.root;
            if (currentOwner !== reference.root) throw new Error("The authored entry no longer belongs to the saved Sarga project.");
            const document = await vscode.workspace.openTextDocument(uri);
            if (document.isDirty) throw new Error("Save the Sarga source before running or recording this entry.");
            const text = document.getText();
            const range = restoreRunRange(source, text);
            if (!range) throw new Error("The authored selection changed. Select the current entry in the editor.");
            selection = {
                workspace: target.workspace,
                subject: { source: { uri: source.uri, version: document.version, range } },
            };
            source = pinRunSource(source.uri, text, range);
        }
        const context = await this.requests.read<ActionContextResult>("sarga/actions/context", selection);
        const selected = runEntries(context, selection, mode, source).filter(item => sameRunEntry(reference, item.reference));
        if (selected.length !== 1) {
            throw new Error("The SDK could not identify the same eligible entry in the current selection. Select it again in the editor.");
        }
        return selected[0];
    }

    private async argumentsFor(prepared: PreparedEntryLaunch): Promise<readonly string[] | undefined> {
        if (!prepared.destination.acceptsArguments) return [];
        const value = await vscode.window.showInputBox({
            title: "Sarga Launch Arguments",
            value: "[]",
            prompt: 'Enter the argument list as a JSON array, for example ["-log", "-windowed"].',
            validateInput: text => parseRunArguments(text) ? undefined : "Enter a JSON array of strings.",
        });
        return value === undefined ? undefined : parseRunArguments(value);
    }

    private belongsToFolder(entry: RunEntryReference, folder?: vscode.WorkspaceFolder): boolean {
        const owner = vscode.workspace.getWorkspaceFolder(vscode.Uri.parse(entry.root));
        return !!owner && (!folder || owner.uri.toString() === folder.uri.toString());
    }

    private nativeConfiguration(name: string, key: string, id: string): vscode.DebugConfiguration {
        return { type: "sarga", request: "launch", name, [key]: id };
    }

    private saved(): readonly SavedRunConfiguration[] {
        return this.state.get<readonly SavedRunConfiguration[]>(storageKey, []).filter(item => item?.version === 1);
    }
}

function entryLabel(mode: EntryMode, entry: RunEntryReference): string {
    const action = mode === "debug" ? "Debug" : "Run";
    const environment = entry.family === "game" ? entry.buildEnvironment : undefined;
    const platform = environment && [environment.platform, environment.architecture, environment.profile].join(" / ");
    return [`${action} ${entry.entry}`, `${entry.module} · ${entry.target}`, entry.variant, entry.role, platform]
        .filter(Boolean).join(" · ");
}

function requireTrust(): void {
    if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before running or debugging a Sarga entry.");
}

function revisions(offered: OfferedRunEntry, prepared: PreparedEntryLaunch): Readonly<Record<string, string>> {
    return {
        "Project or SDK": JSON.stringify([prepared.target.sdk, prepared.target.graphFingerprint, prepared.target.dialect]),
        Source: offered.reference.source?.digest ?? "",
        Build: JSON.stringify([prepared.action.id, prepared.action.variant, prepared.action.inputRevision]),
        Destination: JSON.stringify(prepared.destination),
    };
}
