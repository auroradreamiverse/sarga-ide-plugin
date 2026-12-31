import * as vscode from "vscode";
import type { ProjectSnapshot, TargetModel, TargetRef, WorkspaceRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";
import { ProjectTreeItem } from "./VsCodeProjectTree";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";

export class VsCodeProjectActions {
    constructor(
        private readonly source: Pick<VsCodeSourceFeatures, "projectFor">,
        private readonly requests: Pick<SargaRequests, "command" | "read">,
    ) {}

    bind(): vscode.Disposable[] {
        return [
            this.requests.command("sarga.selectTarget", location => this.selectTarget(location)),
        ];
    }

    async activeTarget(location?: unknown): Promise<TargetRef | undefined> {
        if (location instanceof ProjectTreeItem) return this.treeTarget(location);
        const resource = await this.location(location);
        if (!resource) return undefined;
        const change = await this.source.projectFor(resource);
        const project = change?.project;
        if (!project?.targets.length) throw new Error("Open a Sarga project with declared targets.");
        return project.active ?? (await this.pickTarget(project))?.ref;
    }

    async workspaceFor(resource: vscode.Uri): Promise<WorkspaceRef | undefined> {
        const change = await this.source.projectFor(resource);
        if (change?.presentation) return change.presentation.workspace;
        if (change?.project?.presentation) return change.project.presentation.workspace;
        return change?.project?.workspace;
    }

    private async selectTarget(location: unknown): Promise<void> {
        if (location instanceof ProjectTreeItem) {
            const target = await this.treeTarget(location);
            if (target) await this.requests.read<TargetModel>("sarga/project/select", target);
            return;
        }
        const resource = await this.location(location);
        if (!resource) return;
        const context = await this.source.projectFor(resource);
        if (!context?.project) throw new Error("Open a Sarga project before selecting a target.");
        const item = await this.pickTarget(context.project);
        if (item) await this.requests.read<TargetModel>("sarga/project/select", item.ref);
    }

    private async treeTarget(item: ProjectTreeItem): Promise<TargetRef | undefined> {
        const { root, module, target } = item.selection;
        const change = await this.source.projectFor(vscode.Uri.parse(root));
        const project = change?.project;
        if (!project || project.workspace.root !== root) {
            throw new Error("The selected Sarga project is no longer available.");
        }
        if (target) {
            const current = project.targets.find(({ ref }) => ref.workspace.id === target.workspace.id &&
                ref.module === target.module && ref.target === target.target);
            if (!current) throw new Error("The selected Sarga target is no longer available.");
            return current.ref;
        }
        const choices = module === undefined ? project.targets : project.targets.filter(({ ref }) => ref.module === module);
        if (!choices.length) throw new Error("The selected Sarga module has no declared targets.");
        const active = choices.find(({ ref }) => ref.target === project.active?.target && ref.module === project.active.module);
        return (active ?? (choices.length === 1 ? choices[0] : await this.pickTarget({ ...project, targets: choices })))?.ref;
    }

    private async pickTarget(project: ProjectSnapshot): Promise<TargetModel | undefined> {
        const selected = await vscode.window.showQuickPick(project.targets.map(model => ({
            label: `${model.ref.module} · ${model.ref.target}`,
            description: model.ref.dialect === "JAVA" ? "Java syntax" : "Kotlin syntax",
            model,
        })), { title: "Sarga target" });
        return selected?.model;
    }

    private async location(argument?: unknown): Promise<vscode.Uri | undefined> {
        if (isUri(argument)) return argument;
        return vscode.window.activeTextEditor?.document.uri ?? await this.folder(undefined);
    }

    private async folder(argument?: unknown): Promise<vscode.Uri | undefined> {
        const document = isUri(argument) ? argument : vscode.window.activeTextEditor?.document.uri;
        const known = document && vscode.workspace.getWorkspaceFolder(document)?.uri;
        if (known) return known;
        const folders = vscode.workspace.workspaceFolders ?? [];
        if (folders.length === 1) return folders[0].uri;
        if (folders.length > 1) return (await vscode.window.showWorkspaceFolderPick({ placeHolder: "Select a Sarga workspace folder" }))?.uri;
        return (await vscode.window.showOpenDialog({ canSelectFolders: true, canSelectFiles: false, canSelectMany: false }))?.[0];
    }
}

function isUri(value: unknown): value is vscode.Uri {
    return value instanceof vscode.Uri && value.scheme === "file";
}
