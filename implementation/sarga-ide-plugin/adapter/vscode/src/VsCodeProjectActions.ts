import * as vscode from "vscode";
import { DocumentationView, ProjectSnapshot, ScaffoldPlan, ScaffoldRequest, SourceDialect, TargetModel, TargetRef } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";

export class VsCodeProjectActions {
    constructor(
        private readonly source: VsCodeSourceFeatures,
        private readonly requests: SargaRequests,
    ) {}

    bind(): vscode.Disposable[] {
        return [
            this.requests.command("sarga.newProject", location => this.create("project", location)),
            this.requests.command("sarga.newModule", location => this.create("module", location)),
            this.requests.command("sarga.newSubmodule", location => this.create("submodule", location)),
            this.requests.command("sarga.importProject", location => this.importProject(location)),
            this.requests.command("sarga.selectTarget", location => this.selectTarget(location)),
            this.requests.command("sarga.browseDocumentation", location => this.browseDocumentation(location)),
        ];
    }

    async activeTarget(location?: unknown): Promise<TargetRef | undefined> {
        const resource = await this.location(location);
        if (!resource) return undefined;
        const change = await this.source.projectFor(resource);
        if (change?.needsImport) throw new Error("Import the updated Sarga project before selecting a target.");
        const project = change?.project;
        if (!project?.targets.length) throw new Error("Import the Sarga project before using its targets.");
        return project.active ?? (await this.pickTarget(project))?.ref;
    }

    private async importProject(location: unknown): Promise<void> {
        const folder = isUri(location) ? location : await this.folder(undefined);
        if (!folder) return;
        const { workspace } = await this.requests.read<ProjectSnapshot>("sarga/project/open", { root: folder.toString() });
        const grant = await reviewGrant(workspace, "gradle.import", "", "Import the selected Sarga project?",
            vscode.Uri.parse(workspace.root).fsPath);
        if (grant) await this.requests.run<ProjectSnapshot>("sarga/project/refresh", grant, "Importing Sarga project");
    }

    private async selectTarget(location: unknown): Promise<void> {
        const resource = await this.location(location);
        if (!resource) return;
        const context = await this.source.projectFor(resource);
        if (!context?.project || context.needsImport) throw new Error("Import the Sarga project before selecting a target.");
        const item = await this.pickTarget(context.project);
        if (item) await this.requests.read<TargetModel>("sarga/project/select", item.ref);
    }

    private async create(kind: ScaffoldRequest["kind"], location: unknown): Promise<void> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before creating a Sarga project or module.");
        const folder = await this.folder(location);
        if (!folder) return;
        const project = await this.project(folder);
        const projectRoot = vscode.Uri.parse(project.workspace.root);
        const selected = isUri(location) ? location : folder;
        const parent = kind === "module" ? projectRoot : selected;
        let parentModule: string | undefined;
        if (kind === "submodule") {
            const modules = [...new Set(project.targets.map(target => target.ref.module).filter(path => path !== ":"))];
            if (!modules.length) throw new Error("Import the Sarga project and choose an existing Gradle module.");
            parentModule = await vscode.window.showQuickPick(modules, { title: "Parent Gradle module" });
            if (!parentModule) return;
        }
        const name = await vscode.window.showInputBox({
            title: kind === "project" ? "New Sarga project" : "New Sarga module",
            prompt: "Directory name",
            validateInput: candidate => /^[A-Za-z0-9][A-Za-z0-9_-]*$/.test(candidate)
                ? undefined : "Use letters, digits, hyphens, or underscores.",
        });
        if (!name) return;
        const dialect = kind === "project" ? await this.dialect() : project.dialect;
        if (!dialect) return;
        const starter = dialect === "KOTLIN" ? await vscode.window.showQuickPick([
            { label: "SDK starter", id: "default" as const, description: "Includes the supported example and smoke targets" },
            { label: "Empty project", id: "empty" as const },
        ], { title: "Sarga starter" }) : { id: "empty" as const };
        if (!starter) return;
        const selection: ScaffoldRequest = {
            workspace: project.workspace, parent: parent.toString(), name, kind, dialect,
            sdk: project.active?.sdk ?? "sarga", starter: starter.id, modules: [], capabilities: [], targets: [],
            wrapper: kind === "project", parentModule,
        };
        const plan = await this.requests.read<ScaffoldPlan>("sarga/project/preview", selection);
        const detail = plan.changes.map(change => `${change.before ? "Update" : "Create"} ${vscode.Uri.parse(change.path).fsPath}`).join("\n");
        const grant = await reviewGrant(plan.workspace, "project.create", plan.fingerprint,
            "Apply the reviewed Sarga project files?", detail);
        if (!grant) return;
        const created = await this.requests.read<string>("sarga/project/create", { selection: plan, grant });
        const destination = vscode.Uri.parse(created);
        if (kind === "project") await vscode.commands.executeCommand("vscode.openFolder", destination, { forceNewWindow: true });
        else await vscode.commands.executeCommand("revealInExplorer", destination);
    }

    private async browseDocumentation(location: unknown): Promise<void> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before starting the SDK documentation browser.");
        const target = await this.activeTarget(location);
        if (!target) return;
        const view = await this.requests.run<DocumentationView>("sarga/documentation/browse", { target }, "Opening Sarga documentation");
        await vscode.env.openExternal(vscode.Uri.parse(view.url));
    }

    private async project(folder: vscode.Uri): Promise<ProjectSnapshot> {
        const existing = (await this.source.projectFor(folder))?.project;
        if (existing) return existing;
        return this.requests.read<ProjectSnapshot>("sarga/project/open", { root: folder.toString() });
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

    private async dialect(): Promise<SourceDialect | undefined> {
        return (await vscode.window.showQuickPick([
            { label: "Kotlin syntax", id: "KOTLIN" as const },
            { label: "Java syntax", id: "JAVA" as const },
        ], { title: "Project-wide Sarga syntax" }))?.id;
    }
}

function isUri(value: unknown): value is vscode.Uri {
    return value instanceof vscode.Uri && value.scheme === "file";
}
