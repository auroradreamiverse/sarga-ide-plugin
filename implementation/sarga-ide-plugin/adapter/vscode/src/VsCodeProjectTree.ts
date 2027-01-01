import { randomUUID } from "node:crypto";
import { basename, dirname, isAbsolute, relative, resolve, sep } from "node:path";
import * as vscode from "vscode";
import { gameEntrySelections, ProjectTreeInventory } from "./ProjectTreeInventory";
import type { InventoryEntry, NativeGameEntry } from "./ProjectTreeInventory";
import type { ProjectChange, ProjectSnapshot, TargetModel, TargetRef, WorkspaceInventoryChange, WorkspaceRef } from "./SargaProtocol";
import type { PresentationBoardRef, StoryboardView } from "./CreativeProtocol";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";
import { BuildItemReview, buildItemTitle, BuildHierarchyKind, type BuildHierarchyItem, type BuildHierarchyStage } from "./BuildHierarchyProtocol";
import type { BuildMeasurementBinding, BuildMeasurementQuery } from "./BuildMeasurementProtocol";
import { VsCodeMeasurementView } from "./VsCodeMeasurementView";
import { VsCodeBuildHierarchyView } from "./VsCodeBuildHierarchyView";
import { projectItemMenu, projectItemProblem, type ProjectItemCommand } from "./ProjectItemMenu";
import { VsCodeProjectSidebar } from "./VsCodeProjectSidebar";
import { storyboardModules } from "./StoryboardModules";

type TreeKind = "gameTargets" | "gameEntry" | "project" | "module" | "target" | "section" | "entry" | "notice" | "projectStoryboards" | "storyboardModule" | "projectModules" | "storyboardBranch" | "projectPipelines" | "buildItem" | "measurement";

export interface ProjectTreeSelection {
    readonly root: string;
    readonly module?: string;
    readonly storyboardRoot?: string;
    readonly target?: TargetRef;
    readonly section?: "tests";
    readonly entry?: InventoryEntry;
    readonly buildItem?: BuildHierarchyItem;
    readonly pipelineStage?: BuildPlacement;
    readonly gameEntry?: NativeGameEntry;
    readonly measurement?: MeasurementSelection;
}

interface ProjectOutputs {
    storyboards(workspace: WorkspaceRef, token: vscode.CancellationToken,
        showPage?: (boards: readonly StoryboardView[]) => void): Promise<readonly StoryboardView[]>;
    openModule(root: string, project: string): Promise<WorkspaceRef>;
    openBoard(ref: PresentationBoardRef, project: string): Promise<void>;
}

export class ProjectTreeItem extends vscode.TreeItem {
    readonly children: ProjectTreeItem[] = [];
    runMeasurements?: readonly BuildMeasurementBinding[];
    storyboardFolders?: readonly ProjectTreeItem[];
    hierarchy?: { readonly workspace: WorkspaceRef; readonly items: ReadonlyMap<string, BuildHierarchyItem>; readonly parents: readonly string[] };

    constructor(readonly kind: TreeKind, id: string, label: string, readonly selection: ProjectTreeSelection,
        collapsibleState: vscode.TreeItemCollapsibleState = vscode.TreeItemCollapsibleState.None,
        readonly gameTarget = false) {
        super(label, collapsibleState);
        this.id = id;
        this.contextValue = `sarga.${kind}`;
    }
}

/** Maintains the workspace tree and cancels reads for replaced or detached projects. */
export class VsCodeProjectTree implements vscode.TreeDataProvider<ProjectTreeItem>, vscode.Disposable {
    private readonly changes = new vscode.EventEmitter<ProjectTreeItem | undefined>();
    readonly onDidChangeTreeData = this.changes.event;
    private readonly choiceChanges = new vscode.EventEmitter<void>();
    readonly onDidChangeProjects = this.choiceChanges.event;
    private readonly projects = new Map<string, { change: ProjectChange; item: ProjectTreeItem }>();
    private selectedRoot?: string;
    private createdProject?: string;
    private readonly createdModules = new Map<string, string>();
    private sidebar?: VsCodeProjectSidebar;
    private readonly sections = new Map<string, ProjectTreeItem>();
    private readonly reads = new Map<ProjectTreeItem, vscode.CancellationTokenSource>();
    private readonly bindings: vscode.Disposable[] = [];
    private readonly hierarchyView = new VsCodeBuildHierarchyView(
        workspace => this.isCurrentWorkspace(workspace),
        (workspace, item, input) => this.openOutput(workspace.root,
            () => this.loadMeasurement({ workspace, itemSelector: item.selector, input }, buildItemTitle(item))),
    );
    private readonly measurementView = new VsCodeMeasurementView();
    private readonly selectedMeasurements = new Map<string, MeasurementSelection>();
    private readonly runStages = new Map<string, ProjectTreeItem>();
    private measurementRead = 0;

    constructor(private readonly source: Pick<VsCodeSourceFeatures, "onProjectChanged"> & Partial<Pick<VsCodeSourceFeatures, "onInventoryChanged">>,
        private readonly inventory: ProjectTreeInventory, private readonly outputs: ProjectOutputs) {}

    bind(extensionUri?: vscode.Uri, openNewModule?: (workspace: WorkspaceRef, label: string) => Promise<void>,
        runItemAction?: (item: ProjectTreeItem, action: ProjectItemCommand) => Promise<void>): void {
        const sidebar = extensionUri && new VsCodeProjectSidebar(extensionUri, this, openNewModule, runItemAction);
        this.sidebar = sidebar;
        if (sidebar) this.bindings.push(sidebar, sidebar.register());
        const inventory = this.source.onInventoryChanged?.(change => this.inventoryChanged(change));
        if (inventory) this.bindings.push(inventory);
        this.bindings.push(
            this.source.onProjectChanged(change => this.projectChanged(change)),
            vscode.commands.registerCommand("sarga.revealStoryboardSection", async (root: string) => {
                const key = [...this.projects.keys()].find(path => resolve(vscode.Uri.parse(path).fsPath) === resolve(vscode.Uri.parse(root).fsPath));
                if (!key) return;
                const current = this.projects.get(key)?.item;
                if (!current) return;
                this.select(key);
                const section = (await this.getChildren(current)).find(child => child.kind === "projectStoryboards");
                if (section) sidebar?.reveal(section);
            }),
            vscode.commands.registerCommand("sarga.openBuildItem", (item: ProjectTreeItem) => this.openBuildItem(item)),
            vscode.commands.registerCommand("sarga.openMeasurement", (item: ProjectTreeItem) =>
                this.openOutput(item.selection.root, () => this.openMeasurement(item))),
            vscode.commands.registerCommand("sarga.openProjectBoard", (root: string, ref: PresentationBoardRef) =>
                this.openOutput(root, () => this.outputs.openBoard(ref, root))),
        );
    }

    getTreeItem(item: ProjectTreeItem): vscode.TreeItem {
        return item;
    }

    runStageContexts(origin: ProjectTreeItem) {
        const { hierarchy, selection } = origin;
        const pipeline = selection.pipelineStage?.pipeline ??
            (selection.buildItem?.kind === BuildHierarchyKind.Pipeline ? selection.buildItem : undefined);
        const project = this.projects.get(selection.root)?.change.project;
        const tokens = new Map<string, string>();
        if (project && hierarchy && pipeline && this.isCurrentWorkspace(hierarchy.workspace)) {
            for (const stage of pipeline.stages ?? []) {
                const producer = hierarchy.items.get(stage.itemId);
                if (!producer) continue;
                const id = randomUUID();
                const node = this.buildNode(origin, project, producer, hierarchy.items, [pipeline.id], { pipeline, stage });
                this.runStages.set(id, node);
                tokens.set(stage.id, id);
            }
        }
        return {
            context: (stage: string, review: BuildItemReview) => {
                const token = tokens.get(stage);
                const node = token && this.runStage(token);
                if (!node) return undefined;
                node.runMeasurements = review.measurements.filter(binding => binding.query.itemSelector === node.selection.buildItem?.selector);
                const actions = this.itemActions(node).filter(action => ["build", "run", "debug"].includes(action));
                if (!actions.length) return undefined;
                const unavailable = actions.flatMap(action => {
                    const reason = this.itemActionProblem(node, action);
                    return reason ? [[`sargaBlocked.${action}`, true]] : [];
                });
                return { sargaRunStage: token, preventDefaultContextMenuItems: true,
                    sargaDebugReason: this.itemActionProblem(node, "debug"),
                    ...Object.fromEntries(actions.map(action => [`sargaItem.${action}`, true])),
                    ...Object.fromEntries(unavailable) };
            },
            dispose: () => { for (const id of tokens.values()) this.runStages.delete(id); },
        };
    }

    runStage(token: string): ProjectTreeItem | undefined {
        const node = this.runStages.get(token);
        return node?.hierarchy && this.isCurrentWorkspace(node.hierarchy.workspace) ? node : undefined;
    }

    itemActions(item: ProjectTreeItem): readonly ProjectItemCommand[] {
        const project = this.projects.get(item.selection.root)?.change.project;
        const { target, module } = item.selection;
        const scope = project?.targets.filter(model => target ? sameTreeTarget(model.ref, target) : !module || model.ref.module === module);
        return projectItemMenu(item, this.itemTarget(item), scope, !!this.itemBuildTarget(item));
    }

    itemActionProblem(item: ProjectTreeItem, action: ProjectItemCommand): string | undefined {
        return projectItemProblem(item, action, this.itemTarget(item));
    }

    itemTarget(item: ProjectTreeItem): TargetModel | undefined {
        const project = this.projects.get(item.selection.root)?.change.project;
        const { target, buildItem } = item.selection;
        if (!project) return undefined;
        if (target) return project.targets.find(model => sameTreeTarget(model.ref, target));
        if (buildItem?.kind !== BuildHierarchyKind.Pipeline || !buildItem.source) return undefined;
        const source = vscode.Uri.parse(buildItem.source).fsPath;
        const owners = Object.entries(project.declaredModules ?? {}).flatMap(([module, uri]) => {
            const base = vscode.Uri.parse(uri).fsPath;
            const path = relative(base, source);
            return isAbsolute(path) || path === ".." || path.startsWith(`..${sep}`) ? [] : [{ module, size: base.length }];
        }).sort((left, right) => right.size - left.size);
        const preferred = project.targets.filter(({ ref }) => ref.module === owners[0]?.module);
        return preferred.length === 1 ? preferred[0] : undefined;
    }

    itemBuildTarget(item: ProjectTreeItem): TargetModel | undefined {
        const owner = this.itemTarget(item);
        if (owner || item.selection.buildItem?.kind !== BuildHierarchyKind.Pipeline) return owner;
        const project = this.projects.get(item.selection.root)?.change.project;
        for (const id of item.selection.buildItem.libraryTargets ?? []) {
            const declared = project?.targets.find(({ ref }) => id === (ref.target.startsWith(":")
                ? ref.target : `${ref.module === ":" ? "" : ref.module}:${ref.target}`));
            if (declared) return declared;
        }
        return undefined;
    }

    buildMeasurements(item: BuildHierarchyItem, workspace: WorkspaceRef) {
        return (item.measurementInputs ?? []).flatMap(input => {
            const binding = this.measurementSelection({ workspace, itemSelector: item.selector, input }).binding;
            return binding ? [binding] : [];
        });
    }

    itemPipeline(target: TargetRef, selector: string) {
        return this.inventory.pipeline(target, selector);
    }

    get activeRoot(): string | undefined { return this.selectedRoot; }

    itemSource(item: ProjectTreeItem, includeMeasurement = true) {
        const workspace = this.itemWorkspace(item);
        if (!workspace) throw new Error("Select the current Sarga project.");
        const { buildItem, measurement, target } = item.selection;
        return this.inventory.buildItemSource({
            workspace, itemId: buildItem?.id, gameTarget: item.gameTarget ? target : undefined,
            measurement: includeMeasurement ? measurement?.query : undefined,
            variant: includeMeasurement ? measurement?.binding?.variant : undefined,
        });
    }

    itemWorkspace(item: ProjectTreeItem): WorkspaceRef | undefined {
        const current = this.activeWorkspace;
        return current?.root === item.selection.root ? current : undefined;
    }

    get activeProject(): ProjectSnapshot | undefined {
        return this.selectedRoot ? this.projects.get(this.selectedRoot)?.change.project : undefined;
    }

    get activeWorkspace(): WorkspaceRef | undefined {
        return this.activeProject?.workspace;
    }

    get declaredFolderPaths(): { roots: string[]; modules: string[] } {
        const snapshots = [...this.projects.values()].flatMap(({ change }) => change.project ? [change.project] : []);
        return {
            roots: snapshots.map(project => normalizedFolderPath(project.workspace.root)),
            modules: snapshots.flatMap(project => Object.values(project.declaredModules ?? {}).map(normalizedFolderPath)),
        };
    }

    choices(): readonly { root: string; label: string; path: string }[] {
        return [...this.projects].map(([root, { item }]) => ({
            root, label: typeof item.label === "string" ? item.label : item.label?.label ?? root,
            path: vscode.Uri.parse(root).fsPath,
        })).sort((left, right) => left.label.localeCompare(right.label) || left.path.localeCompare(right.path));
    }

    selectWhenDiscovered(destination: vscode.Uri): void {
        const path = resolve(destination.fsPath);
        const installed = [...this.projects.keys()].find(root => resolve(vscode.Uri.parse(root).fsPath) === path);
        if (installed) this.select(installed);
        else this.createdProject = path;
    }

    revealCreatedModule(root: string, module: string): void {
        this.createdModules.set(root, module);
        this.revealModuleWhenPresent(root);
    }

    private revealModuleWhenPresent(root: string): void {
        const module = this.createdModules.get(root);
        const snapshot = this.projects.get(root)?.change.project;
        if (!module || root !== this.selectedRoot || !snapshot?.declaredModules?.[module] || !this.sidebar) return;
        const path = [module];
        for (let parent = moduleParent(module); parent; parent = moduleParent(parent)) path.unshift(parent);
        this.createdModules.delete(root);
        this.sidebar.revealPath([treeId(treeId(root), "projectModules"), ...path.map(id => treeId(root, id))]);
    }

    select(root: string): void {
        if (!this.projects.has(root) || root === this.selectedRoot) return;
        this.invalidate(this.selectedRoot);
        this.selectedRoot = root;
        this.changes.fire(undefined);
        this.revealModuleWhenPresent(root);
    }

    async getChildren(item?: ProjectTreeItem, showPage?: (items: ProjectTreeItem[]) => void): Promise<ProjectTreeItem[]> {
        if (!item) {
            const selected = this.selectedRoot && this.projects.get(this.selectedRoot);
            return selected ? [selected.item] : [];
        }
        const record = this.projects.get(item.selection.root);
        if (!record) return [];
        const { change } = record;
        const project = change.project;
        const presentation = change.presentation ?? project?.presentation;
        switch (item.kind) {
            case "project": {
                const problems = change.diagnostics
                    .filter(diagnostic => diagnostic.code !== "sdk.connection" && diagnostic.code !== "sdk.project-ide-unavailable")
                    .map(diagnostic => this.notice(item, diagnostic.message, diagnostic.code));
                const pipelines = project ? this.projectSection(item, "projectPipelines", "Pipelines", "type-hierarchy") : undefined;
                const games = project && this.gameTargets(project);
                const modules = project && this.moduleIds(project).size
                    ? this.projectSection(item, "projectModules", "Modules", "folder-library") : undefined;
                const storyboards = presentation || project ? this.projectSection(item, "projectStoryboards", "Storyboards", "preview") : undefined;
                const entries = [pipelines, games, modules, storyboards].filter((entry): entry is ProjectTreeItem => !!entry).concat(problems);
                return entries.length ? entries : [this.notice(item, "No declared modules or targets")];
            }
            case "projectPipelines":
                return project ? this.projectContents(item, async token => {
                    const graph = await this.inventory.hierarchy(project.workspace, token);
                    const items = new Map(graph.items.map(entry => [entry.id, entry]));
                    return [
                        ...graph.items.filter(entry => entry.kind === BuildHierarchyKind.Pipeline).map(entry => this.buildNode(item, project, entry, items, [])),
                        ...graph.diagnostics.map(problem => this.notice(item, problem.message, problem.code)),
                    ];
                }) : [];
            case "buildItem": {
                const { buildItem } = item.selection;
                if (!project || !buildItem || !item.hierarchy) return [];
                const { items, parents } = item.hierarchy;
                return [
                    ...(buildItem.measurementInputs ?? []).map(input => this.measurementNode(item, project.workspace, buildItem, input)),
                    ...buildChildren(buildItem, items, parents, item.selection.pipelineStage)
                        .map(child => this.buildNode(item, project, child.item, items, parents, child.placement)),
                ];
            }
            case "projectStoryboards": {
                const empty = "No storyboards in this project.";
                if (presentation?.catalogue) {
                    return this.projectContents(item, token => this.storyboardRows(item, presentation.workspace, token, showPage), empty);
                }
                return this.projectContents(item, async token => {
                    const problem = change.diagnostics.find(diagnostic => diagnostic.code.startsWith("PRESENTATION_"));
                    if (problem) return [this.notice(item, problem.message, problem.code)];
                    return this.storyboardFolders(item, await storyboardModules(vscode.Uri.parse(item.selection.root).fsPath, token));
                }, empty);
            }
            case "storyboardModule":
                return this.projectContents(item, async token => {
                    const { storyboardRoot, root } = item.selection;
                    const workspace = await this.outputs.openModule(storyboardRoot!, root);
                    return token.isCancellationRequested ? [] : this.storyboardRows(item, workspace, token, showPage);
                }, "No storyboards in this module.");
            case "storyboardBranch":
            case "gameTargets":
                return item.children;
            case "projectModules":
                return project ? this.modules(project) : [];
            case "module":
                return project ? [
                    ...this.modules(project, item.selection.module),
                    ...project.targets.filter(target => target.ref.module === item.selection.module && !target.gameTarget &&
                        target.kind === "TEST" && target.capabilities.available.includes("tests.discover")).map(target => this.target(project, target)),
                ] : [];
            case "target": {
                const categories = this.testSections(item, project);
                const model = project?.targets.find(target => item.selection.target && sameTreeTarget(target.ref, item.selection.target));
                if (!model?.gameTarget || !item.gameTarget || model.buildActions.length ||
                    !model.capabilities.available.includes("build.actions.list")) return [...item.children, ...categories];
                return this.projectContents(item, async token =>
                    [...this.gameEntries(item, await this.inventory.gameEntries(model.ref, token)), ...categories]);
            }
            case "section":
                return this.contents(item, project);
            default:
                return [];
        }
    }

    dispose(): void {
        for (const binding of this.bindings.splice(0)) binding.dispose();
        this.runStages.clear();
        this.hierarchyView.dispose();
        this.measurementView.dispose();
        this.selectedMeasurements.clear();
        this.invalidate();
        this.projects.clear();
        this.changes.dispose();
        this.choiceChanges.dispose();
    }

    private projectChanged(change: ProjectChange): void {
        const previous = this.projects.get(change.root);
        if (!change.project && !change.presentation && !change.diagnostics.length) {
            if (this.projects.delete(change.root)) {
                this.invalidate(change.root);
                this.createdModules.delete(change.root);
                if (this.selectedRoot === change.root) {
                    this.selectedRoot = this.projects.keys().next().value;
                    this.changes.fire(undefined);
                } else {
                    this.choiceChanges.fire();
                }
            }
            return;
        }
        const item = previous?.item ?? new ProjectTreeItem("project", treeId(change.root),
            projectLabel(vscode.Uri.parse(change.root).fsPath), { root: change.root }, vscode.TreeItemCollapsibleState.Expanded);
        item.resourceUri = vscode.Uri.parse(change.root);
        item.iconPath = new vscode.ThemeIcon("root-folder");
        item.description = change.project ? dialectLabel(change.project.dialect) : change.presentation ? "Presentation" : "Project unavailable";
        item.tooltip = change.root;
        this.projects.set(change.root, { change, item });
        if (this.createdProject === resolve(vscode.Uri.parse(change.root).fsPath)) {
            this.createdProject = undefined;
            this.select(change.root);
        }
        this.selectedRoot ??= change.root;
        this.invalidate(change.root);
        if (this.selectedRoot === change.root) this.changes.fire(previous?.item === item ? item : undefined);
        else if (!previous) this.choiceChanges.fire();
        this.revealModuleWhenPresent(change.root);
    }

    private inventoryChanged(change: WorkspaceInventoryChange): void {
        for (const section of this.sections.values()) {
            if (section.selection.root !== change.workspace.root) continue;
            const kind = section.kind === "projectPipelines" ? "PIPELINES" : section.kind === "projectStoryboards" ? "STORYBOARDS" :
                section.selection.section?.toUpperCase();
            if (!change.sections.some(changed => changed === kind)) continue;
            for (const [pending, read] of this.reads) {
                if (pending === section) read.cancel();
            }
            this.changes.fire(section);
        }
    }

    private isCurrentWorkspace(workspace: WorkspaceRef): boolean {
        const current = this.activeWorkspace;
        return current?.root === workspace.root && current.id === workspace.id && current.revision === workspace.revision;
    }

    private openBuildItem(node: ProjectTreeItem): void {
        if (node.selection.buildItem && node.hierarchy) {
            this.hierarchyView.open(node.hierarchy.workspace, node.hierarchy.items, node.selection.buildItem, node.selection.pipelineStage?.stage.id);
        }
    }

    private buildNode(parent: ProjectTreeItem, project: ProjectSnapshot, item: BuildHierarchyItem,
        items: ReadonlyMap<string, BuildHierarchyItem>, ancestors: readonly string[], placement?: BuildPlacement): ProjectTreeItem {
        const parents = [...ancestors, item.id];
        const target = project.targets.find(({ ref }) => item.targetId === (ref.target.startsWith(":")
            ? ref.target : `${ref.module === ":" ? "" : ref.module}:${ref.target}`))?.ref;
        const children = buildChildren(item, items, parents, placement);
        const state = children.length || item.measurementInputs?.length ? vscode.TreeItemCollapsibleState.Collapsed : vscode.TreeItemCollapsibleState.None;
        const label = placement?.stage.id ?? buildItemTitle(item);
        const row = new ProjectTreeItem("buildItem", treeId(parent.id, item.id, placement?.stage.id), label,
            { root: project.workspace.root, module: target?.module, target, buildItem: item, pipelineStage: placement }, state);
        row.hierarchy = { workspace: project.workspace, items, parents };
        row.iconPath = new vscode.ThemeIcon(buildIcons[item.kind]);
        row.command = { command: "sarga.openBuildItem", title: "Open", arguments: [row] };
        row.tooltip = item.selector;
        return row;
    }

    private measurementNode(parent: ProjectTreeItem, workspace: WorkspaceRef, item: BuildHierarchyItem, input: string): ProjectTreeItem {
        const query = { workspace, itemSelector: item.selector, input };
        const selection = this.measurementSelection(query);
        const label = input.split("/").at(-2) ?? input;
        const row = new ProjectTreeItem("measurement", treeId(parent.id, input), label, { ...parent.selection, measurement: selection });
        row.iconPath = new vscode.ThemeIcon("wrench");
        row.command = { command: "sarga.openMeasurement", title: "Open", arguments: [row] };
        return row;
    }

    private async openMeasurement(row: ProjectTreeItem): Promise<void> {
        const selection = row.selection.measurement;
        if (!selection) return;
        await this.loadMeasurement(selection.query, row.selection.buildItem?.selector.replace(/^:/u, "") ?? selection.query.itemSelector);
    }

    private measurementSelection(query: BuildMeasurementQuery): MeasurementSelection {
        const key = measurementKey(query);
        const selection = this.selectedMeasurements.get(key) ?? { query };
        this.selectedMeasurements.set(key, selection);
        return selection;
    }

    private async loadMeasurement(query: BuildMeasurementQuery, owner: string): Promise<void> {
        if (!this.isCurrentWorkspace(query.workspace)) return;
        const selection = this.measurementSelection(query);
        const read = ++this.measurementRead;
        const set = await this.inventory.measurements(query);
        if (read !== this.measurementRead || !this.isCurrentWorkspace(query.workspace)) return;
        this.measurementView.show(owner, set, binding => {
            if (!this.isCurrentWorkspace(query.workspace)) return;
            selection.binding = binding;
        }, selection.binding?.variant);
    }

    private gameTargets(project: ProjectSnapshot): ProjectTreeItem | undefined {
        const games = project.targets.filter(target => target.gameTarget);
        if (!games.length) return undefined;
        const { root } = project.workspace;
        const section = new ProjectTreeItem("gameTargets", treeId(root, "game-targets"), "Game Targets",
            { root }, vscode.TreeItemCollapsibleState.Expanded);
        section.iconPath = new vscode.ThemeIcon("device-desktop");
        section.children.push(...games.map(target => this.target(project, target, true)));
        return section;
    }

    private moduleIds(project: ProjectSnapshot): Set<string> {
        const ids = new Set<string>();
        for (const id of [...Object.keys(project.declaredModules ?? {}), ...project.targets.map(target => target.ref.module)]) {
            const names = id.split(":").filter(Boolean);
            for (let depth = 1; depth <= names.length; depth++) ids.add(`:${names.slice(0, depth).join(":")}`);
        }
        return ids;
    }

    private modules(project: ProjectSnapshot, parent?: string): ProjectTreeItem[] {
        const { root } = project.workspace;
        return [...this.moduleIds(project)].sort().filter(module => moduleParent(module) === parent).map(module => {
            const item = new ProjectTreeItem("module", treeId(root, module), module.split(":").at(-1)!,
                { root, module }, vscode.TreeItemCollapsibleState.Collapsed);
            const resource = project.declaredModules?.[module] ?? project.targets.find(target => target.ref.module === module)?.ref.moduleRoot;
            if (resource) item.resourceUri = vscode.Uri.parse(resource);
            item.iconPath = new vscode.ThemeIcon("folder");
            item.tooltip = module;
            return item;
        });
    }

    private target(project: ProjectSnapshot, { ref, kind, gameTarget, buildActions }: TargetModel, game = false): ProjectTreeItem {
        const root = project.workspace.root;
        const item = new ProjectTreeItem("target", treeId(root, ref.module, ref.target, game ? "game" : undefined),
            game && gameTarget ? gameTarget.target.targetId.split(":").at(-1) || ref.target : ref.target,
            { root, module: ref.module, target: ref }, vscode.TreeItemCollapsibleState.Collapsed, game);
        const active = project.active?.module === ref.module && project.active.target === ref.target;
        item.description = [game ? gameTarget?.target.role : kind, active ? "Selected" : undefined].filter(Boolean).join(" · ");
        item.tooltip = `${root}\n${ref.module} · ${ref.target} · ${dialectLabel(ref.dialect)}`;
        item.iconPath = new vscode.ThemeIcon("target");
        if (game) item.children.push(...this.gameEntries(item, gameEntrySelections(buildActions)));
        return item;
    }

    private gameEntries(item: ProjectTreeItem, entries: readonly NativeGameEntry[]): ProjectTreeItem[] {
        return entries.map(gameEntry => {
            const { id } = gameEntry;
            const entry = new ProjectTreeItem("gameEntry", treeId(item.id, id), id.split(":").at(-1) || id,
                { ...item.selection, gameEntry });
            entry.iconPath = new vscode.ThemeIcon("play");
            entry.tooltip = id;
            return entry;
        });
    }

    private testSections(item: ProjectTreeItem, project?: ProjectSnapshot): ProjectTreeItem[] {
        const target = item.selection.target;
        const model = project?.targets.find(entry => target && sameTreeTarget(entry.ref, target));
        if (!target || !model?.capabilities.available.includes("tests.discover")) return [];
        const id = this.sectionId(target);
        const previous = this.sections.get(id);
        if (previous) return [previous];
        const category = new ProjectTreeItem("section", id, "Tests", { ...item.selection, section: "tests" },
            vscode.TreeItemCollapsibleState.Collapsed);
        this.sections.set(id, category);
        return [category];
    }

    private async contents(item: ProjectTreeItem, project?: ProjectSnapshot): Promise<ProjectTreeItem[]> {
        const { target, section } = item.selection;
        if (!target || !section || !this.current(item, project)) return [];
        const cancellation = new vscode.CancellationTokenSource();
        this.reads.get(item)?.cancel();
        this.reads.set(item, cancellation);
        try {
            const result = await this.inventory.tests(target, cancellation.token);
            if (cancellation.token.isCancellationRequested) return [];
            return result.length ? result.map(entry => this.entry(item, entry)) : [this.notice(item, "No tests")];
        } catch (failure) {
            return cancellation.token.isCancellationRequested ? [] :
                [this.notice(item, failure instanceof Error ? failure.message : String(failure))];
        } finally {
            if (this.reads.get(item) === cancellation) this.reads.delete(item);
            cancellation.dispose();
        }
    }

    private current(item: ProjectTreeItem, project?: ProjectSnapshot): boolean {
        const selected = item.selection.target;
        return !!selected && !!project?.targets.some(({ ref }) => sameTreeTarget(ref, selected));
    }

    private entry(parent: ProjectTreeItem, entry: InventoryEntry): ProjectTreeItem {
        const item = new ProjectTreeItem("entry", treeId(parent.id, entry.id), entry.label, { ...parent.selection, entry });
        if (!entry.actionSubject) item.contextValue = "sarga.summary";
        item.description = entry.detail;
        item.tooltip = [entry.label, entry.detail, entry.resource].filter(Boolean).join("\n");
        return item;
    }

    private notice(parent: ProjectTreeItem, message: string, code = ""): ProjectTreeItem {
        const item = new ProjectTreeItem("notice", treeId(parent.id, code, message), message, parent.selection);
        item.iconPath = new vscode.ThemeIcon("info");
        item.tooltip = [code, message].filter(Boolean).join("\n");
        return item;
    }

    private projectSection(parent: ProjectTreeItem, kind: "projectStoryboards" | "projectModules" | "projectPipelines", title: string, icon: string) {
        const id = treeId(parent.id, kind);
        const previous = this.sections.get(id);
        if (previous) return previous;
        const item = new ProjectTreeItem(kind, id, title, parent.selection, vscode.TreeItemCollapsibleState.Collapsed);
        item.iconPath = new vscode.ThemeIcon(icon);
        this.sections.set(id, item);
        return item;
    }

    private outputItem(parent: ProjectTreeItem, id: string, title: string, command: string, ref: PresentationBoardRef) {
        const item = new ProjectTreeItem("entry", treeId(parent.id, id), title, parent.selection);
        item.contextValue = "sarga.storyboard";
        item.command = { command, title, arguments: [parent.selection.root, ref] };
        return item;
    }

    private storyboardFolders(root: ProjectTreeItem, owners: readonly string[]): ProjectTreeItem[] {
        const folders = new Map<string, ProjectTreeItem>();
        const project = vscode.Uri.parse(root.selection.root).fsPath;
        root.children.length = 0;
        for (const owner of owners) {
            let parent = root;
            let path = project;
            for (const name of relative(project, owner).split(sep)) {
                path = resolve(path, name);
                let node = folders.get(path);
                if (!node) {
                    const scoped = path === owner ? vscode.Uri.file(owner).toString() : undefined;
                    node = new ProjectTreeItem(scoped ? "storyboardModule" : "storyboardBranch",
                        treeId(root.id, path), storyboardLabel(name), { ...root.selection, storyboardRoot: scoped },
                        vscode.TreeItemCollapsibleState.Collapsed);
                    node.iconPath = new vscode.ThemeIcon("folder");
                    folders.set(path, node);
                    parent.children.push(node);
                }
                parent = node;
            }
        }
        for (const node of folders.values()) {
            if (node.kind === "storyboardModule") node.storyboardFolders = [...node.children];
        }
        return root.children;
    }

    private async storyboardRows(item: ProjectTreeItem, workspace: WorkspaceRef, token: vscode.CancellationToken,
        showPage?: (items: ProjectTreeItem[]) => void): Promise<ProjectTreeItem[]> {
        const folders = item.storyboardFolders ?? [];
        const rows = (boards: readonly StoryboardView[]) => [...folders, ...this.storyboardTree(item, boards)];
        return rows(await this.outputs.storyboards(workspace, token, boards => {
            if (showPage && !token.isCancellationRequested) {
                showPage([...rows(boards), this.notice(item, "Loading storyboards…")]);
            }
        }));
    }

    private storyboardTree(root: ProjectTreeItem, boards: readonly StoryboardView[]): ProjectTreeItem[] {
        const branches = new Map<string, ProjectTreeItem>();
        const branch = (parent: ProjectTreeItem, kind: string, id: string, label: string) => {
            const key = treeId(parent.id, kind, id);
            const existing = branches.get(key);
            if (existing) return existing;
            const item = new ProjectTreeItem("storyboardBranch", key, label, parent.selection, vscode.TreeItemCollapsibleState.Collapsed);
            parent.children.push(item);
            branches.set(key, item);
            return item;
        };
        root.children.length = 0;
        for (const board of boards) {
            const ref = board.presentationBoard;
            if (!ref) continue;
            const location = board.catalogueLocation;
            let parent = root;
            for (const module of location?.modulePath ?? []) {
                parent = branch(parent, "module", module.id, module.title ?? storyboardLabel(module.id.split("/").at(-1) ?? module.id));
            }
            const type = location?.boardType ?? board.sdkIdentity?.kind ?? "storyboard";
            const category = branch(parent, "type", type, storyboardLabel(type.split(".").at(-1) ?? type));
            const leaf = this.outputItem(category, ref.boardId, board.title, "sarga.openProjectBoard", ref);
            leaf.description = location?.version;
            category.children.push(leaf);
        }
        return root.children;
    }

    private async projectContents(item: ProjectTreeItem,
        read: (token: vscode.CancellationToken) => Promise<ProjectTreeItem[]>, empty = "No items"): Promise<ProjectTreeItem[]> {
        const cancellation = new vscode.CancellationTokenSource();
        this.reads.get(item)?.cancel();
        this.reads.set(item, cancellation);
        try {
            const entries = await read(cancellation.token);
            if (cancellation.token.isCancellationRequested) return [];
            return entries.length ? entries : [this.notice(item, empty)];
        } catch (failure) {
            return cancellation.token.isCancellationRequested ? [] :
                [this.notice(item, failure instanceof Error ? failure.message : String(failure))];
        } finally {
            if (this.reads.get(item) === cancellation) this.reads.delete(item);
            cancellation.dispose();
        }
    }

    private async openOutput(root: string, open: () => Promise<void>): Promise<void> {
        if (root !== this.selectedRoot) return;
        try {
            await open();
        } catch (failure) {
            await vscode.window.showErrorMessage(failure instanceof Error ? failure.message : String(failure));
        }
    }

    private sectionId(target: TargetRef): string {
        return treeId(target.workspace.root, target.module, target.target, "tests");
    }

    private invalidate(root?: string): void {
        for (const [item, request] of this.reads) {
            if (root && item.selection.root !== root) continue;
            this.reads.delete(item);
            request.cancel();
        }
        for (const [id, item] of this.sections) {
            if (!root || item.selection.root === root) this.sections.delete(id);
        }
    }
}

const buildIcons: Readonly<Record<BuildHierarchyKind, string>> = {
    [BuildHierarchyKind.Pipeline]: "type-hierarchy",
    [BuildHierarchyKind.Assembly]: "layers",
    [BuildHierarchyKind.Component]: "symbol-class",
    [BuildHierarchyKind.Operation]: "symbol-method",
    [BuildHierarchyKind.GameTarget]: "device-desktop",
};

interface MeasurementSelection {
    readonly query: BuildMeasurementQuery;
    binding?: BuildMeasurementBinding;
}

function measurementKey(query: BuildMeasurementQuery): string {
    return treeId(query.workspace.id, String(query.workspace.revision), query.itemSelector, query.input);
}

interface BuildPlacement {
    readonly pipeline: BuildHierarchyItem;
    readonly stage: BuildHierarchyStage;
}

interface BuildChild {
    readonly item: BuildHierarchyItem;
    readonly placement?: BuildPlacement;
}

function buildChildren(item: BuildHierarchyItem, items: ReadonlyMap<string, BuildHierarchyItem>,
    ancestors: readonly string[], parent?: BuildPlacement): BuildChild[] {
    const direct = item.uses.flatMap(id => {
        const child = items.get(id);
        return child && !ancestors.includes(id) ? [child] : [];
    });
    const pipeline = item.kind === BuildHierarchyKind.Pipeline ? item : parent?.pipeline;
    const steps = pipeline?.stages ?? [];
    const nestedIds = new Set(steps.flatMap(stage => stage.dependencies));
    const placements = pipeline ? steps.flatMap(stage => {
        const selected = items.get(stage.itemId);
        const matches = pipeline === item ? !nestedIds.has(stage.id) : parent?.stage.dependencies.includes(stage.id);
        return selected && matches && !ancestors.includes(selected.id) ? [{ item: selected, placement: { pipeline, stage } }] : [];
    }) : [];
    const represented = new Set((pipeline === item ? steps : placements.map(child => child.placement.stage)).map(stage => stage.itemId));
    return [...placements, ...direct.filter(child => !represented.has(child.id)).map(child => ({ item: child }))];
}

function moduleParent(module: string): string | undefined {
    const index = module.lastIndexOf(":");
    return index > 0 ? module.slice(0, index) : undefined;
}

function projectLabel(path: string): string {
    const folder = basename(path);
    const dialect = folder.toLowerCase();
    const variant = dialect === "kotlin" || dialect === "java";
    const name = variant ? basename(dirname(path)) : folder;
    const readable = name.replace(/^sarga[-_]/iu, "").split(/[-_]+/u)
        .map(word => word.charAt(0).toUpperCase() + word.slice(1)).join(" ") || name;
    return variant ? `${readable} · ${dialect === "java" ? "Java" : "Kotlin"}` : readable;
}

function treeId(...parts: readonly (string | undefined)[]): string {
    return JSON.stringify(parts);
}

function dialectLabel(dialect: ProjectSnapshot["dialect"]): string {
    return dialect === "JAVA" ? "Java syntax" : "Kotlin syntax";
}

export function sameTreeTarget(left: TargetRef, right: TargetRef): boolean {
    return left.workspace.id === right.workspace.id && left.workspace.revision === right.workspace.revision &&
        left.workspace.root === right.workspace.root && left.module === right.module && left.target === right.target &&
        left.sdk === right.sdk && left.graphFingerprint === right.graphFingerprint && left.dialect === right.dialect;
}


function storyboardLabel(value: string): string {
    return value.split(/[-_]/u).map(part => part.charAt(0).toUpperCase() + part.slice(1)).join(" ");
}

function normalizedFolderPath(uri: string): string {
    return vscode.Uri.parse(uri).path.replace(/\/$/u, "");
}
