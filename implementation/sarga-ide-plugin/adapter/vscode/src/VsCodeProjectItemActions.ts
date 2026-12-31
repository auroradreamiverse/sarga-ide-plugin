import type { PipelineRun } from "./CreativeProtocol";
import type { OperationProgress } from "./SargaProtocol";
import type { RunDebuggerObserver } from "./VsCodeRunDebugger";
import * as vscode from "vscode";
import { BuildHierarchyKind, type BuildItemReview } from "./BuildHierarchyProtocol";
import type { ContextualActionCandidate, PipelineSelection } from "./ActionContextProtocol";
import { projectItemProblem, type ProjectItemCommand } from "./ProjectItemMenu";
import type { NativeGameEntry } from "./ProjectTreeInventory";
import { escapeHtml, type ReadOnlyViews } from "./ReadOnlyViews";
import type { TargetModel } from "./SargaProtocol";
import type { VsCodeCreativeViews } from "./VsCodeCreativeViews";
import type { VsCodeContextualActions } from "./VsCodeContextualActions";
import type { ProjectTreeItem, VsCodeProjectTree } from "./VsCodeProjectTree";
import type { VsCodeRunDebugViews } from "./VsCodeRunDebugViews";
import type { VsCodeTargetDetails } from "./VsCodeTargetDetails";

export class VsCodeProjectItemActions {
    constructor(private readonly tree: VsCodeProjectTree, private readonly contextual: VsCodeContextualActions,
        private readonly views: ReadOnlyViews, private readonly targets: VsCodeTargetDetails,
        private readonly creative: VsCodeCreativeViews, private readonly execution: Pick<VsCodeRunDebugViews, "buildItem" | "gameBuild" | "runItem" | "stopRun" | "detachRun">) {}

    async open(item: ProjectTreeItem, action: ProjectItemCommand): Promise<void> {
        const workspace = this.tree.itemWorkspace(item);
        if (!workspace) return;
        const { buildItem, gameEntry, measurement } = item.selection;
        const target = action === "build" || action === "run" || action === "debug" ? this.tree.itemBuildTarget(item) : this.tree.itemTarget(item);
        if (action === "open") {
            if ((buildItem || item.contextValue === "sarga.storyboard") && item.command) await vscode.commands.executeCommand(item.command.command, ...item.command.arguments ?? []);
            else if (gameEntry && target) this.showGameEntry(target, gameEntry);
            else if (target) await this.targets.open(undefined, target.ref);
            return;
        }
        if (action === "source") {
            const source = await this.tree.itemSource(item);
            await this.views.openSource(source.uri, source, true);
            return;
        }
        if (action === "tests") {
            const entry = item.selection.entry?.actionSubject;
            if (entry && "workflow" in entry && "test" in entry.workflow) {
                await this.contextual.openSelection({ workspace, subject: entry },
                    entry.workflow.test.suite ? "test.run-suite" : "test.run-case");
            } else {
                await this.contextual.openTreeScope(item, "test.run");
            }
            return;
        }
        if (!target) throw new Error("The selected build item has no exact owning target.");
        if (action === "build" && (gameEntry || item.gameTarget)) {
            const label = `${target.gameTarget?.target.targetId ?? target.ref.target}${gameEntry ? ` › ${gameEntry.id}` : ""}`;
            await this.execution.gameBuild(target.ref, label, gameEntry?.id);
            return;
        }
        if (action === "build" && buildItem) {
            const measurements = item.runMeasurements ?? this.tree.buildMeasurements(buildItem, workspace);
            await this.execution.buildItem({ target: target.ref, itemId: buildItem.id, measurements });
            return;
        }
        if ((action === "run" || action === "debug") && buildItem) {
            const placement = item.selection.pipelineStage;
            const measurements = item.runMeasurements ?? this.tree.buildMeasurements(buildItem, workspace);
            const runScope = placement ? { pipelineId: placement.pipeline.id, stageId: placement.stage.id } : {};
            await this.execution.runItem({ target: target.ref, itemId: buildItem.id, measurements, runScope },
                (review, observe) => this.launchAuthored(review, observe), this.tree.runStageContexts(item), {
                    build: review => this.execution.buildItem({
                        target: review.query.target, itemId: review.item.id, measurements: review.measurements,
                    }),
                    debugProblem: review => projectItemProblem(item, "debug", target, review.measurements),
                    debug: (review, report) => this.debugAuthored(review, report),
                    stop: run => this.execution.stopRun(run),
                    detach: run => this.execution.detachRun(run),
                    showDebug: action === "debug",
                });
            return;
        }
        const binding = measurement?.binding;
        if (binding && action !== "artefacts" &&
            vscode.Uri.parse(binding.variant).fsPath !== vscode.Uri.joinPath(vscode.Uri.parse(workspace.root), binding.query.input).fsPath) {
            throw new Error("The selected Sarga action does not currently admit this measurement override.");
        }
        if (gameEntry && action === "artefacts") {
            await this.creative.entryResults(target.ref, gameEntry.id);
            return;
        }
        if (action === "artefacts" && item.selection.pipelineStage) {
            const placement = item.selection.pipelineStage;
            const registration = await this.tree.itemPipeline(target.ref, placement.pipeline.selector);
            if (!registration) throw new Error("The selected pipeline has no current Sarga registration.");
            await this.creative.itemResults(registration, target.ref, placement.stage.id);
            return;
        }
        if (gameEntry || item.gameTarget) {
            const actionId = gameActions[action];
            const matches = (candidate: ContextualActionCandidate) => !!gameEntry && candidate.entryId === gameEntry.id &&
                gameEntry.actions.some(expected => candidate.buildAction?.id === expected.id &&
                    candidate.buildAction.variant === expected.variant && candidate.buildAction.inputRevision === expected.inputRevision);
            if (actionId) await this.contextual.openSelection({ workspace, subject: { target: target.ref } }, actionId,
                gameEntry ? matches : undefined);
            return;
        }
        if (!buildItem) return;
        if (buildItem.kind === BuildHierarchyKind.Pipeline && action === "artefacts") {
            const registration = await this.tree.itemPipeline(target.ref, buildItem.selector);
            if (!registration?.ref) throw new Error("The selected pipeline has no current Sarga registration.");
            const pipeline = { request: { target: target.ref, pipeline: registration.ref, registration, inputs: [] } };
            await this.contextual.openSelection({ workspace, subject: { workflow: { pipeline } } }, "pipeline.results");
            return;
        }
        const source = await this.tree.itemSource(item, false);
        if (action === "artefacts") {
            await this.contextual.openSelection({ workspace, subject: { resource: source.uri } }, "results.source");
        }
    }

    private async debugAuthored(review: BuildItemReview, report: RunDebuggerObserver): Promise<void> {
        const { item, source, query: { target } } = review;
        if (!source.contentDigest) throw new Error("Sarga did not verify the authored source revision.");
        await this.contextual.openSelection({ workspace: target.workspace, subject: { resource: source.uri } },
            "source.debug-entry", candidate => candidate.sourceEntry?.selector === item.selector &&
                candidate.sourceEntry.declaration.uri === source.uri &&
                candidate.sourceEntry.declaration.contentDigest === source.contentDigest &&
                candidate.target?.graphFingerprint === target.graphFingerprint &&
                candidate.target.target === target.target && candidate.target.module === target.module, report);
    }

    private async launchAuthored(review: BuildItemReview, observe: (event: OperationProgress<PipelineRun>) => void): Promise<void> {
        const { item, source, placement, query: { target } } = review;
        const workspace = target.workspace;
        if (placement || item.kind === BuildHierarchyKind.Pipeline) {
            const selector = placement?.pipeline.selector ?? item.selector;
            const registration = await this.tree.itemPipeline(target, selector);
            const origin = placement?.source ?? source;
            if (!registration?.ref || registration.ref.identity !== origin.contentDigest || registration.ref.uri !== origin.uri) {
                throw new Error("The authored pipeline changed. Review it again.");
            }
            const request: PipelineSelection = { target, pipeline: registration.ref, registration, inputs: [], stageId: placement?.stage.id };
            if (placement) {
                await this.creative.runReviewedStage({ ...request, itemReview: review }, observe);
            } else {
                await this.contextual.openSelection({ workspace, subject: { workflow: { pipeline: { request } } } }, "pipeline.run");
            }
            return;
        }
        await this.contextual.openSelection({ workspace, subject: { resource: source.uri } },
            "source.run-declared-operation", candidate => candidate.sourceEntry?.selector === item.selector &&
                candidate.sourceEntry.declaration.uri === source.uri);
    }

    private showGameEntry(target: TargetModel, entry: NativeGameEntry): void {
        const name = entry.id.split(":").at(-1) || entry.id;
        const rows = entry.actions.map(action => [action.variant, action.native?.role ?? action.roles.join(", "),
            action.platform, action.architecture].map(value => escapeHtml(value)));
        this.views.panel(name, () => `<!doctype html><html lang="en"><meta charset="UTF-8">
<body><h1>${escapeHtml(name)}</h1><p>${escapeHtml(target.gameTarget?.target.targetId ?? target.ref.target)} · ${escapeHtml(entry.id)}</p>
<table><thead><tr><th>Variant</th><th>Role</th><th>Platform</th><th>Architecture</th></tr></thead>
<tbody>${rows.map(row => `<tr>${row.map(value => `<td>${value}</td>`).join("")}</tr>`).join("")}</tbody></table>
</body></html>`);
    }


}

const gameActions: Partial<Record<ProjectItemCommand, string>> = {
    runGame: "game.run", debugGame: "game.debug", artefacts: "game.results", tests: "test.run",
};
