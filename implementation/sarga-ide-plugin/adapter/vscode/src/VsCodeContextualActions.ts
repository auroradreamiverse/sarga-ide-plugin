import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type {
    ActionContextResult, ActionContextScope, ActionContextSelection, ActionContextSubject,
    ContextualAction, ContextualActionCandidate,
} from "./ActionContextProtocol";
import type { Diagnostic } from "./SargaProtocol";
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
        private readonly pickOperation: () => Promise<string | undefined>,
        private readonly preparation: Pick<VsCodeActionPreparation, "prepare">,
    ) {}

    bind(): vscode.Disposable[] {
        return [
            this.requests.command("sarga.operationActions", async () => {
                const selected = await this.pickOperation();
                if (selected) await this.openSelection({ subject: { workflow: { operationId: selected } } });
            }),
        ];
    }

    dispose(): void {
        this.active?.cancel();
    }

    async openSelection(selection: ActionContextSelection, actionId?: string,
        accepts?: (candidate: ContextualActionCandidate) => boolean): Promise<void> {
        this.active?.cancel();
        const cancellation = new vscode.CancellationTokenSource();
        this.active = cancellation;
        const expected = selection.workspace;
        const subscription = this.source.onProjectChanged(change => {
            const current = change.project?.workspace ?? change.presentation?.workspace;
            if (expected?.root === change.root && !isDeepStrictEqual(expected, current)) cancellation.cancel();
        });
        let dispatch: (() => Promise<void>) | undefined;
        try {
            dispatch = await this.choose(selection, cancellation.token, actionId, accepts);
        } catch (failure) {
            if (!cancellation.token.isCancellationRequested) throw failure;
        } finally {
            subscription.dispose();
            if (this.active === cancellation) this.active = undefined;
            cancellation.dispose();
        }
        await dispatch?.();
    }

    async openTreeScope(item: ProjectTreeItem, actionId: string): Promise<void> {
        const selection = await this.treeSelection(item);
        if (selection) await this.openSelection(selection, actionId);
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
        actionId?: string,
        accepts?: (candidate: ContextualActionCandidate) => boolean): Promise<(() => Promise<void>) | undefined> {
        const initial = await this.read(selection, token);
        if (token.isCancellationRequested) return;
        const applicable = initial.actions.filter(action => (!actionId || action.id === actionId) &&
            (action.id === resolveDependenciesAction || this.handlers.has(action.id)));
        if (!applicable.length) {
            void vscode.window.showInformationMessage(actionId
                ? "This Sarga action is unavailable for the selected item."
                : "No Sarga actions apply to this selection.");
            return;
        }
        const choices = applicable.map(action => ({ ...choiceLabel(action.label, action.diagnostic), action }));
        const selected = actionId ? choices[0]
            : await vscode.window.showQuickPick(choices, { title: "Choose an operation action", matchOnDetail: true }, token);
        if (!selected) return;

        const candidates = candidatesAtScope(selected.action, initial.scope, selection.subject);
        const options = accepts ? candidates.filter(accepts) : candidates;
        if (accepts && !options.length && !selected.action.diagnostic) {
            void vscode.window.showInformationMessage("Sarga did not offer this action for the exact selected entry.");
            return;
        }
        if (isSourceEditorAction(selected.action.id) && !options.length && !selected.action.diagnostic) {
            void vscode.window.showInformationMessage("Select the active Sarga target for this document before using its editing actions.");
            return;
        }
        const candidate = options.length > 1
            ? (await vscode.window.showQuickPick(options.map(choice => ({
                ...candidateLabel(choice), candidate: choice,
            })), { title: selected.label, matchOnDetail: true }, token))?.candidate
            : options[0];
        if ((options.length > 0 && !candidate) || token.isCancellationRequested) return;

        const refreshed = await this.read(selection, token);
        if (token.isCancellationRequested) return;
        const action = refreshed.actions.find(item => item.id === selected.action.id);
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
        if (selected.action.diagnostic || candidate?.diagnostic ||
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
    void vscode.window.showWarningMessage("The Sarga selection changed. Invoke the action again.");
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
