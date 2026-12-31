import * as vscode from "vscode";
import { BuildHierarchyKind } from "./BuildHierarchyProtocol";
import type { ContextualActionCandidate } from "./ActionContextProtocol";
import type { ProjectItemCommand } from "./ProjectItemMenu";
import type { NativeGameEntry } from "./ProjectTreeInventory";
import { escapeHtml, type ReadOnlyViews } from "./ReadOnlyViews";
import type { TargetModel } from "./SargaProtocol";
import type { VsCodeCreativeViews } from "./VsCodeCreativeViews";
import type { VsCodeContextualActions } from "./VsCodeContextualActions";
import type { ProjectTreeItem, VsCodeProjectTree } from "./VsCodeProjectTree";
import type { VsCodeTargetDetails } from "./VsCodeTargetDetails";

export class VsCodeProjectItemActions {
    constructor(private readonly tree: VsCodeProjectTree, private readonly contextual: VsCodeContextualActions,
        private readonly views: ReadOnlyViews, private readonly targets: VsCodeTargetDetails,
        private readonly creative: VsCodeCreativeViews) {}

    async open(item: ProjectTreeItem, action: ProjectItemCommand): Promise<void> {
        const workspace = this.tree.itemWorkspace(item);
        if (!workspace) return;
        const { buildItem, gameEntry, measurement } = item.selection;
        const target = this.tree.itemTarget(item);
        if (action === "open") {
            if (buildItem && item.command) await vscode.commands.executeCommand(item.command.command, ...item.command.arguments ?? []);
            else if (gameEntry && target) this.showGameEntry(target, gameEntry);
            else if (target) await this.targets.open(undefined, target.ref);
            return;
        }
        if (action === "source") {
            const file = item.gameTarget ? vscode.Uri.joinPath(vscode.Uri.parse(workspace.root), "sarga.project.json").toString()
                : await this.authoredSource(item, target);
            await this.views.openSource(file);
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
        if (buildItem.kind === BuildHierarchyKind.Pipeline && action !== "build") {
            const registration = await this.tree.itemPipeline(target.ref, buildItem.selector);
            if (!registration?.ref) throw new Error("The selected pipeline has no current Sarga registration.");
            const pipeline = { request: { target: target.ref, pipeline: registration.ref, registration, inputs: [] } };
            const actionId = action === "artefacts" ? "pipeline.results" : action === "run" ? "pipeline.run" : undefined;
            if (actionId) await this.contextual.openSelection({ workspace, subject: { workflow: { pipeline } } }, actionId);
            return;
        }
        if (action === "build") {
            await this.contextual.openSelection({ workspace, subject: { target: target.ref } }, "build.target");
            return;
        }
        const resource = await this.authoredSource(item, target, false);
        const actionId = action === "artefacts" ? "results.source" : action === "run" ? "source.run-declared-operation" : "source.debug-entry";
        await this.contextual.openSelection({ workspace, subject: { resource } }, actionId,
            action === "artefacts" ? undefined : candidate => candidate.sourceEntry?.selector === buildItem.selector);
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

    private async authoredSource(item: ProjectTreeItem, target?: TargetModel, measurement = true): Promise<string> {
        const selected = item.selection;
        const workspace = this.tree.itemWorkspace(item);
        if (!workspace) throw new Error("Select the current Sarga project.");
        if (measurement && selected.measurement) {
            return selected.measurement.binding?.variant ??
                vscode.Uri.joinPath(vscode.Uri.parse(workspace.root), selected.measurement.query.input).toString();
        }
        if (selected.buildItem?.source) return selected.buildItem.source;
        const sourceType = selected.buildItem?.sourceType;
        if (!sourceType || !target) throw new Error("Sarga did not expose a source for the selected item.");
        const parts = sourceType.split(".");
        const candidates = target.sources.flatMap(root => parts.map((_, offset) =>
            vscode.Uri.joinPath(vscode.Uri.parse(root), ...parts.slice(offset, -1), `${parts.at(-1)}.sarga`)));
        for (const uri of candidates) {
            try {
                if ((await vscode.workspace.fs.stat(uri)).type === vscode.FileType.File) return uri.toString();
            } catch (failure) {
                if (!(failure instanceof vscode.FileSystemError) || failure.code !== "FileNotFound") throw failure;
            }
        }
        throw new Error("The registered Sarga source could not be located.");
    }
}

const gameActions: Partial<Record<ProjectItemCommand, string>> = {
    build: "game.build", runGame: "game.run", debugGame: "game.debug", artefacts: "game.results", tests: "test.run",
};
