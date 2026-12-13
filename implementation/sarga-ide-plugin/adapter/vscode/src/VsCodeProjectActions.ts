import { resolve } from "node:path";
import * as vscode from "vscode";
import {
    GameStarterSelection, ProjectSnapshot, ScaffoldPlan, ScaffoldRequest, ScaffoldStarter, ScaffoldStarterQuery,
    SourceDialect, TargetModel, TargetRef, WorkspaceRef,
} from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { ProjectTreeItem } from "./VsCodeProjectTree";
import { owningProjectModule, projectModuleRoots } from "./VsCodeSourceFeatures";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";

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

    async workspaceFor(resource: vscode.Uri, kind: "presentation" | "sdk" = "presentation"): Promise<WorkspaceRef | undefined> {
        const change = await this.source.projectFor(resource);
        if (kind === "presentation") {
            if (change?.presentation) return change.presentation.workspace;
            if (change?.project?.presentation) return change.project.presentation.workspace;
        }
        if (change?.needsImport) {
            throw new Error(kind === "presentation"
                ? "Import the updated Sarga project before opening its storyboard."
                : "Refresh the Sarga project before opening its saved output.");
        }
        return change?.project?.workspace;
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

    async create(kind: ScaffoldRequest["kind"], location: unknown): Promise<void> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before creating a Sarga project or module.");
        const context = await this.scaffoldContext(kind, location);
        if (!context) return;
        const { folder, project, parentModule } = context;
        const dialect = kind === "project" ? await this.dialect() : project.dialect;
        if (!dialect) return;
        const query: ScaffoldStarterQuery = {
            workspace: project.workspace, kind, dialect, sdk: project.active?.sdk ?? "sarga", parent: folder.toString(),
        };
        const choice = await this.starter(query, parentModule);
        if (!choice) return;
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
            "Apply the reviewed Sarga project files?", this.reviewDetail(plan, selection));
        if (!grant) return;
        const created = await this.requests.read<string>("sarga/project/create", { selection: plan, grant });
        const destination = vscode.Uri.parse(created);
        await this.discoverScaffold(selection, plan, destination);
    }

    private async scaffoldContext(kind: ScaffoldRequest["kind"], location: unknown): Promise<ScaffoldContext | undefined> {
        const node = location instanceof ProjectTreeItem ? location.selection : undefined;
        const resource = node ? vscode.Uri.parse(node.root) : isUri(location) ? location : undefined;
        if (kind === "project") {
            const folder = resource ? await this.creationFolder(resource) : await this.folder(undefined);
            if (!folder) return undefined;
            return { folder, project: await this.project(folder) };
        }

        const editor = vscode.window.activeTextEditor?.document.uri;
        const selected = resource ?? (isUri(editor) ? editor : await this.folder(undefined));
        if (!selected) return undefined;
        const change = await this.source.projectFor(selected);
        const project = change?.project;
        if (!project || (node && node.root !== project.workspace.root)) {
            throw new Error(change?.diagnostics.map(diagnostic => diagnostic.message).join("\n") ||
                "Select a discovered Sarga project before adding a module.");
        }
        const root = vscode.Uri.parse(project.workspace.root);
        if (kind === "module") return { folder: root, project };

        const modules = projectModuleRoots(project);
        const selectedModule = node?.module ?? await owningProjectModule(selected, modules);
        const parentModule = selectedModule && selectedModule !== ":" ? selectedModule : await this.chooseParent(modules);
        if (!parentModule) return undefined;
        const parent = modules.get(parentModule);
        if (!parent) throw new Error("The selected Sarga parent module is no longer available.");
        return { folder: vscode.Uri.parse(parent), project, parentModule };
    }

    private async creationFolder(resource: vscode.Uri): Promise<vscode.Uri> {
        const entry = await vscode.workspace.fs.stat(resource);
        if (entry.type & vscode.FileType.Directory) return resource;
        if (resource.path.endsWith("/sarga.project.json") && (entry.type & vscode.FileType.File)) {
            return vscode.Uri.joinPath(resource, "..");
        }
        throw new Error("Choose a local folder for the new Sarga project.");
    }

    private async discoverScaffold(selection: ScaffoldRequest, plan: ScaffoldPlan, destination: vscode.Uri): Promise<void> {
        const newProject = selection.kind === "project";
        const root = newProject ? destination.toString() : selection.workspace.root;
        let problem: string | undefined;
        try {
            const project = await this.requests.read<ProjectSnapshot>("sarga/project/open", { root });
            problem = discoveryProblem(selection, plan, project, destination);
        } catch (failure) {
            problem = failure instanceof Error ? failure.message : String(failure);
        }

        if (problem) {
            void vscode.window.showWarningMessage(`Created ${destination.fsPath}. Sarga discovery reported: ${problem}`);
        }
        if (newProject) {
            await vscode.commands.executeCommand("vscode.openFolder", destination, { forceNewWindow: true });
        } else if (!problem) {
            await vscode.commands.executeCommand("revealInExplorer", destination);
        }
    }

    private async starter(query: ScaffoldStarterQuery, parentModule?: string): Promise<ScaffoldChoice | undefined> {
        const starters = await this.requests.read<readonly ScaffoldStarter[]>("sarga/project/starters", query);
        const eligible = starters.filter(starter => !parentModule || starter.parentModuleIds.includes(parentModule));
        const emptyLabel = `Empty ${query.kind}`;
        const options = eligible.flatMap((starter): ScaffoldChoice[] => {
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
                label: starter.id === "empty" ? emptyLabel : starter.id,
                description,
                detail: (query.kind === "project" ? starter.targetIds : [])
                    .concat(starter.prerequisites.map(item => item.message)).join(" · "),
                prerequisites: starter.prerequisites.map(item => item.message),
                starter,
            }];
        });
        if (!eligible.some(starter => starter.id === "empty")) options.push({ label: emptyLabel, prerequisites: [] });
        const chosen = await vscode.window.showQuickPick(options, { title: "Sarga starter" });
        if (chosen?.prerequisites.length) throw new Error(chosen.prerequisites.join("\n"));
        return chosen;
    }

    private async chooseParent(modules: ReadonlyMap<string, string>): Promise<string | undefined> {
        const choices = [...modules.keys()].filter(id => id !== ":");
        if (!choices.length) throw new Error("Choose an existing Gradle module as the submodule parent.");
        return vscode.window.showQuickPick(choices, { title: "Parent Gradle module" });
    }

    private reviewDetail(plan: ScaffoldPlan, request: ScaffoldRequest): string {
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
        ].filter(Boolean).join(" · ") : undefined;
        return [
            `Destination: ${vscode.Uri.parse(plan.destination).fsPath}`,
            `Parent: ${request.parentModule ? `${request.parentModule} · ` : ""}${vscode.Uri.parse(request.parent).fsPath}`,
            request.dialect === "JAVA" ? "Java syntax" : "Kotlin syntax",
            `SDK: ${request.sdk}${starter?.toolchain ? ` · ${starter.toolchain.sdkRevision}` : ""}`,
            ...(context ? [context] : []), ...files, ...registrations,
        ].join("\n");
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

interface ScaffoldContext {
    readonly folder: vscode.Uri;
    readonly project: ProjectSnapshot;
    readonly parentModule?: string;
}

function discoveryProblem(
    selection: ScaffoldRequest, plan: ScaffoldPlan, project: ProjectSnapshot, destination: vscode.Uri,
): string | undefined {
    const errors = project.problems.filter(item => item.severity.toLowerCase() === "error");
    if (errors.length) return errors.map(item => `${item.code}: ${item.message}`).join("\n");
    if (project.dialect !== selection.dialect) return "The discovered project uses a different Sarga dialect.";
    if (selection.kind !== "project") {
        const module = `${selection.parentModule ?? ""}:${selection.name}`;
        const published = projectModuleRoots(project).get(module);
        if (!published || resolve(vscode.Uri.parse(published).fsPath) !== resolve(destination.fsPath)) {
            return `The current declarations do not register module ${module} at the reviewed location.`;
        }
    }
    const targets = new Set(project.targets.map(({ ref }) => `${ref.module === ":" ? "" : ref.module}:${ref.target}`));
    const missing = (plan.review?.registrations ?? []).flatMap(item => item.targetIds).filter(id => !targets.has(id));
    if (missing.length) return `The current declarations omit the reviewed targets ${missing.join(", ")}.`;
    return undefined;
}
