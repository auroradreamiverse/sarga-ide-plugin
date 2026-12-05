import * as vscode from "vscode";
import {
    GameStarterSelection, ProjectSnapshot, ScaffoldPlan, ScaffoldRequest, ScaffoldStarter, ScaffoldStarterQuery,
    SourceDialect, TargetModel, TargetRef,
} from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { ProjectTreeItem } from "./VsCodeProjectTree";
import { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";

export class VsCodeProjectActions {
    constructor(
        private readonly source: Pick<VsCodeSourceFeatures, "projectFor">,
        private readonly requests: Pick<SargaRequests, "command" | "read" | "run">,
    ) {}

    bind(): vscode.Disposable[] {
        return [
            this.requests.command("sarga.newProject", location => this.create("project", location)),
            this.requests.command("sarga.newModule", location => this.create("module", location)),
            this.requests.command("sarga.newSubmodule", location => this.create("submodule", location)),
            this.requests.command("sarga.importProject", location => this.importProject(location)),
            this.requests.command("sarga.selectTarget", location => this.selectTarget(location)),
        ];
    }

    async activeTarget(location?: unknown): Promise<TargetRef | undefined> {
        if (location instanceof ProjectTreeItem) return this.treeTarget(location);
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
        if (location instanceof ProjectTreeItem) {
            const target = await this.treeTarget(location);
            if (target) await this.requests.read<TargetModel>("sarga/project/select", target);
            return;
        }
        const resource = await this.location(location);
        if (!resource) return;
        const context = await this.source.projectFor(resource);
        if (!context?.project || context.needsImport) throw new Error("Import the Sarga project before selecting a target.");
        const item = await this.pickTarget(context.project);
        if (item) await this.requests.read<TargetModel>("sarga/project/select", item.ref);
    }

    private async treeTarget(item: ProjectTreeItem): Promise<TargetRef | undefined> {
        const { root, module, target } = item.selection;
        const change = await this.source.projectFor(vscode.Uri.parse(root));
        const project = change?.project;
        if (!project || project.workspace.root !== root || change.needsImport) {
            throw new Error("Refresh the selected Sarga project and choose a current target.");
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

    private async create(kind: ScaffoldRequest["kind"], location: unknown): Promise<void> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before creating a Sarga project or module.");
        const folder = await this.folder(location);
        if (!folder) return;
        const project = await this.project(folder);
        const projectRoot = vscode.Uri.parse(project.workspace.root);
        const selected = isUri(location) ? location : folder;
        const dialect = kind === "project" ? await this.dialect() : project.dialect;
        if (!dialect) return;
        const query: ScaffoldStarterQuery = {
            workspace: project.workspace, kind, dialect, sdk: project.active?.sdk ?? "sarga",
            parent: (kind === "module" ? projectRoot : selected).toString(),
        };
        const choice = await this.starter(query);
        if (!choice) return;
        const parentModule = kind === "submodule" ? await this.chooseParent(project, choice.starter) : undefined;
        if (kind === "submodule" && !parentModule) return;
        const name = await vscode.window.showInputBox({
            title: kind === "project" ? "New Sarga project" : "New Sarga module",
            prompt: "Directory name",
            validateInput: candidate => /^[A-Za-z0-9][A-Za-z0-9_-]*$/.test(candidate)
                ? undefined : "Use letters, digits, hyphens, or underscores.",
        });
        if (!name) return;
        const selection: ScaffoldRequest = {
            ...query, name, starter: choice.starter ? undefined : "empty", selectedStarter: choice.starter,
            modules: [], capabilities: [], targets: [], wrapper: kind === "project", parentModule,
            gameSelection: choice.gameSelection,
        };
        const plan = await this.requests.read<ScaffoldPlan>("sarga/project/preview", selection);
        const grant = await reviewGrant(plan.workspace, "project.create", plan.fingerprint,
            "Apply the reviewed Sarga project files?", this.reviewDetail(plan));
        if (!grant) return;
        const created = await this.requests.read<string>("sarga/project/create", { selection: plan, grant });
        const destination = vscode.Uri.parse(created);
        if (kind === "project") await vscode.commands.executeCommand("vscode.openFolder", destination, { forceNewWindow: true });
        else await vscode.commands.executeCommand("revealInExplorer", destination);
    }

    private async starter(query: ScaffoldStarterQuery): Promise<ScaffoldChoice | undefined> {
        const starters = await this.requests.read<readonly ScaffoldStarter[]>("sarga/project/starters", query);
        const options: ScaffoldChoice[] = starters.flatMap((starter): ScaffoldChoice[] => {
            const description = [
                starter.toolchainId,
                starter.toolchain && `Gradle ${starter.toolchain.gradleVersion}`,
                `${starter.wrapperMode} wrapper`,
            ].filter(Boolean).join(" · ");
            const combinations = starter.gameCombinations ?? [];
            if (combinations.length) {
                return combinations.map(({ selection, prerequisites }) => ({
                    label: `${starter.id} · ${selection.combinationId}`,
                    description: `${selection.engineBaseline} · ${description}`,
                    detail: [...selection.targets.map(target => `${target.targetId} (${target.platform})`),
                        ...prerequisites.map(item => item.message)].join(" · "),
                    prerequisites: [...starter.prerequisites, ...prerequisites].map(item => item.message),
                    gameSelection: selection,
                    starter,
                }));
            }
            return [{
                label: starter.id,
                description,
                detail: (query.kind === "project" ? starter.targetIds : [])
                    .concat(starter.prerequisites.map(item => item.message)).join(" · "),
                prerequisites: starter.prerequisites.map(item => item.message),
                starter,
            }];
        });
        options.push({ label: `Empty ${query.kind}`, prerequisites: [] });
        const chosen = await vscode.window.showQuickPick(options, { title: "Sarga starter" });
        if (chosen?.prerequisites.length) throw new Error(chosen.prerequisites.join("\n"));
        return chosen;
    }

    private async chooseParent(project: ProjectSnapshot, starter?: ScaffoldStarter): Promise<string | undefined> {
        const modules = starter?.parentModuleIds ??
            [...new Set(project.targets.map(target => target.ref.module).filter(path => path !== ":"))];
        if (!modules.length) throw new Error("Import the Sarga project and choose an existing Gradle module.");
        return vscode.window.showQuickPick(modules, { title: "Parent Gradle module" });
    }

    private reviewDetail(plan: ScaffoldPlan): string {
        if (plan.diagnostics.length) throw new Error(plan.diagnostics.map(item => item.message).join("\n"));
        const files = (plan.review?.files ?? plan.changes).map(change =>
            `${change.before ? "Update" : "Create"} ${vscode.Uri.parse(change.path).fsPath}`,
        );
        const registrations = (plan.review?.registrations ?? []).flatMap(registration => [
            `Register ${registration.moduleId} · ${registration.targetIds.join(", ")}`,
            ...(registration.gameTargets ?? []).map(({ engineBaseline, target }) =>
                `${target.targetId} · ${target.role} · ${target.platform} ${target.abi} · ${engineBaseline} · ${target.toolProfileId}`),
        ]);
        const selected = plan.review?.selection;
        const starter = selected?.starter;
        const context = starter && selected ? [
            `${starter.id} (revision ${starter.revision})`,
            `${selected.dialect === "JAVA" ? "Java" : "Kotlin"} syntax`,
            starter.toolchainId,
            starter.toolchain && `Gradle ${starter.toolchain.gradleVersion}`,
            `${starter.wrapperMode} wrapper`,
            selected.gameSelection?.combinationId,
            selected.parentModuleId && `Parent ${selected.parentModuleId}`,
        ].filter(Boolean).join(" · ") : undefined;
        return [...(context ? [context] : []), ...files, ...registrations].join("\n");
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

interface ScaffoldChoice extends vscode.QuickPickItem {
    readonly starter?: ScaffoldStarter;
    readonly gameSelection?: GameStarterSelection;
    readonly prerequisites: readonly string[];
}
