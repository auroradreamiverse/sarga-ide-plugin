import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type { ActionContextSelection, ActionPreparationSelection, PreparedActionContext } from "./ActionContextProtocol";
import type { TargetRef } from "./SargaProtocol";
import { diagnosticMessage, reviewGrant } from "./SargaRequests";
import type { SargaRequests } from "./SargaRequests";
import type { ContextualActionInvocation } from "./VsCodeContextualActions";
import { sameTreeTarget } from "./VsCodeProjectTree";

export const resolveDependenciesAction = "project.resolve-dependencies";

/** Prepares the initiating target, then hands its refreshed choice to the workflow's existing review. */
export class VsCodeActionPreparation {
    constructor(private readonly requests: Pick<SargaRequests, "run">) {}

    async prepare(invocation: ContextualActionInvocation): Promise<ContextualActionInvocation | undefined> {
        const { candidate, action, scope } = invocation;
        const resolve = action.id === resolveDependenciesAction;
        if (!resolve && !candidate?.requiresGradlePreparation) return invocation;

        const target = candidate?.target;
        if (!target) throw new Error("Select the target that needs Gradle preparation.");
        const name = `${target.module} · ${target.target}`;
        if (!candidate.requiresGradlePreparation) {
            void vscode.window.showInformationMessage(`Gradle dependencies are current for ${name}.`);
            return undefined;
        }
        const fingerprint = candidate.preparationFingerprint;
        if (!fingerprint) throw new Error("Select a current action with a Gradle preparation fingerprint.");
        const source = scope.source;
        const detail = [
            vscode.Uri.parse(target.workspace.root).fsPath, name,
            source && `${vscode.Uri.parse(source.uri).fsPath} · ${source.range.start}–${source.range.end}`,
        ].filter(Boolean).join("\n");
        const title = resolve ? "Resolve Gradle dependencies for the selected target?" : `Prepare Gradle for ${action.label}?`;
        const grant = await reviewGrant(target.workspace, "gradle.import", fingerprint, title, detail);
        if (!grant) return undefined;

        const selection: ActionPreparationSelection = {
            context: invocation.selection, actionId: action.id, candidate, source: scope.source,
        };
        const prepared = await this.requests.run<PreparedActionContext>("sarga/project/prepareAction", { selection, grant }, resolve ? `Resolving Gradle dependencies for ${name}` : `Preparing Gradle for ${action.label}`);
        if (prepared.diagnostics.length) throw new Error(diagnosticMessage(prepared.diagnostics));

        const ready = this.preparedTarget(prepared, target);
        if (resolve) {
            void vscode.window.showInformationMessage(`Resolved Gradle dependencies for ${name}.`);
            return undefined;
        }
        return this.resume(invocation, prepared, ready);
    }

    private preparedTarget(prepared: PreparedActionContext, target: TargetRef): TargetRef {
        const ready = prepared.target?.ref;
        if (!ready || ready.workspace.id !== target.workspace.id || ready.workspace.root !== target.workspace.root ||
            ready.workspace.revision <= target.workspace.revision || ready.module !== target.module ||
            ready.target !== target.target || !isDeepStrictEqual(prepared.project.workspace, ready.workspace)) {
            throw new Error("Gradle preparation did not return the same Sarga target on a refreshed project revision.");
        }
        return ready;
    }

    private async resume(invocation: ContextualActionInvocation, prepared: PreparedActionContext,
        ready: TargetRef): Promise<ContextualActionInvocation | undefined> {
        const context = prepared.context;
        const action = context?.actions.find(item => item.id === invocation.action.id);
        if (!context || !action || !prepared.reviewRequired ||
            !isDeepStrictEqual(context.scope.workspace, ready.workspace) ||
            !isDeepStrictEqual(context.scope.source, invocation.scope.source)) {
            throw new Error("Open Sarga Actions again to review this target after Gradle preparation.");
        }
        if (action.diagnostic) throw new Error(diagnosticMessage([action.diagnostic]));
        const candidates = action.candidates.filter(choice => choice.target && sameTreeTarget(choice.target, ready) &&
            !choice.requiresGradlePreparation);
        if (!candidates.length) throw new Error("The prepared Sarga target has no current choice for this action.");

        const candidate = candidates.length === 1 ? candidates[0] :
            (await vscode.window.showQuickPick(candidates.map(choice => ({
                label: choice.label, description: choice.diagnostic && "Unavailable", detail: choice.diagnostic?.message,
                candidate: choice,
            })), { title: `Review ${action.label}` }))?.candidate;
        if (!candidate) return undefined;
        if (candidate.diagnostic) throw new Error(diagnosticMessage([candidate.diagnostic]));
        return { selection: preparedSelection(invocation.selection, ready), scope: context.scope, action, candidate };
    }
}

function preparedSelection(selection: ActionContextSelection, target: TargetRef): ActionContextSelection {
    const subject = "target" in selection.subject ? { target } : selection.subject;
    return { workspace: target.workspace, subject };
}
