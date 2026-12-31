import { basename, resolve } from "node:path";
import * as vscode from "vscode";
import { inventorySections, ProjectTreeInventory } from "./ProjectTreeInventory";
import type { InventoryEntry, InventorySection } from "./ProjectTreeInventory";
import type { ArtefactRef, ProjectChange, ProjectSnapshot, TargetModel, TargetRef, WorkspaceInventoryChange, WorkspaceRef } from "./SargaProtocol";
import type { PresentationBoardRef, StoryboardView } from "./CreativeProtocol";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";
import { VsCodeProjectSidebar } from "./VsCodeProjectSidebar";

type TreeKind = "gameTargets" | "gameEntry" | "project" | "module" | "target" | "section" | "entry" | "next" | "notice" | "projectStoryboards" | "projectArtefacts" | "storyboardBranch";

export interface ProjectTreeSelection {
    readonly root: string;
    readonly module?: string;
    readonly target?: TargetRef;
    readonly section?: InventorySection;
    readonly entry?: InventoryEntry;
}

interface ProjectOutputs {
    storyboards(workspace: WorkspaceRef, token: vscode.CancellationToken): Promise<readonly StoryboardView[]>;
    artefacts(workspace: WorkspaceRef, token: vscode.CancellationToken): Promise<readonly ArtefactRef[]>;
    openBoard(ref: PresentationBoardRef): Promise<void>;
    openArtefact(ref: ArtefactRef): Promise<void>;
}

interface InventoryPosition {
    readonly cursor: string;
    readonly revision: string;
    readonly previous: readonly string[];
}

export class ProjectTreeItem extends vscode.TreeItem {
    readonly children: ProjectTreeItem[] = [];

    constructor(readonly kind: TreeKind, id: string, label: string, readonly selection: ProjectTreeSelection,
        collapsibleState: vscode.TreeItemCollapsibleState = vscode.TreeItemCollapsibleState.None,
        readonly page?: InventoryPosition, readonly gameTarget = false) {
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

    constructor(private readonly source: Pick<VsCodeSourceFeatures, "onProjectChanged"> & Partial<Pick<VsCodeSourceFeatures, "onInventoryChanged">>,
        private readonly inventory: ProjectTreeInventory, private readonly outputs: ProjectOutputs) {}

    bind(extensionUri?: vscode.Uri, openNewModule?: (workspace: WorkspaceRef, label: string) => Promise<void>): void {
        const sidebar = extensionUri && new VsCodeProjectSidebar(extensionUri, this, openNewModule);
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
            vscode.commands.registerCommand("sarga.openProjectBoard", (root: string, ref: PresentationBoardRef) =>
                this.openOutput(root, () => this.outputs.openBoard(ref))),
            vscode.commands.registerCommand("sarga.openProjectArtefact", (root: string, ref: ArtefactRef) =>
                this.openOutput(root, () => this.outputs.openArtefact(ref))),
        );
    }

    getTreeItem(item: ProjectTreeItem): vscode.TreeItem {
        return item;
    }

    get activeRoot(): string | undefined { return this.selectedRoot; }

    get activeWorkspace(): WorkspaceRef | undefined {
        return this.selectedRoot ? this.projects.get(this.selectedRoot)?.change.project?.workspace : undefined;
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
        const ids = this.moduleIds(snapshot);
        const path = [module];
        for (let parent = moduleParent(module, ids); parent; parent = moduleParent(parent, ids)) path.unshift(parent);
        this.createdModules.delete(root);
        this.sidebar.revealPath(path.map(id => treeId(root, id)));
    }

    select(root: string): void {
        if (!this.projects.has(root) || root === this.selectedRoot) return;
        this.invalidate(this.selectedRoot);
        this.selectedRoot = root;
        this.changes.fire(undefined);
        this.revealModuleWhenPresent(root);
    }

    async getChildren(item?: ProjectTreeItem): Promise<ProjectTreeItem[]> {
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
                const modules = project ? this.modules(project) : [];
                const problems = change.diagnostics.map(diagnostic => this.notice(item, diagnostic.message, diagnostic.code));
                const storyboards = presentation ? [this.projectAction(item, "View Storyboards", "sarga.openStoryboard", "preview")] : [];
                const artefacts = project ? [this.projectAction(item, "Inspect Artefacts", "sarga.inspectArtefact", "package")] : [];
                const sections = [
                    ...(presentation ? [this.projectSection(item, "projectStoryboards", "Storyboards", "preview")] : []),
                    ...(project ? [this.projectSection(item, "projectArtefacts", "Artefacts", "package")] : []),
                ];
                const games = project && this.gameTargets(project);
                const entries = [...(games ? [games] : []), ...storyboards, ...artefacts, ...sections, ...modules, ...problems];
                return entries.length ? entries : [this.notice(item, "No declared modules or targets")];
            }
            case "projectStoryboards":
                return presentation ? this.projectContents(item, async token =>
                    this.storyboardTree(item, await this.outputs.storyboards(presentation.workspace, token))) : [];
            case "storyboardBranch":
            case "gameTargets":
                return item.children;
            case "projectArtefacts":
                return project ? this.projectContents(item, async token =>
                    (await this.outputs.artefacts(project.workspace, token)).map(ref =>
                        this.outputItem(item, treeId(ref.receiptId, ref.uri), basename(vscode.Uri.parse(ref.uri).path) || ref.format,
                            "sarga.openProjectArtefact", ref))) : [];
            case "module": {
                if (!project) return [];
                const targets = project.targets.filter(target => target.ref.module === item.selection.module && !target.gameTarget);
                const entries = [...this.modules(project, item.selection.module), ...targets.map(target => this.target(project, target))];
                return entries.length ? entries : [this.notice(item, "No declared targets")];
            }
            case "target": {
                const categories = this.categories(item).filter(child => !presentation || child.selection.section !== "storyboards");
                const model = project?.targets.find(target => item.selection.target && sameTreeTarget(target.ref, item.selection.target));
                if (!model?.gameTarget || !item.gameTarget || model.buildActions.length ||
                    !model.capabilities.available.includes("build.actions.list")) return [...item.children, ...categories];
                return this.projectContents(item, async token =>
                    [...this.gameEntries(item, await this.inventory.gameEntries(model.ref, token)), ...categories]);
            }
            case "section":
            case "next":
                return this.contents(item, project);
            default:
                return [];
        }
    }

    runsChanged(target: TargetRef): void {
        const item = this.sections.get(this.sectionId(target, "runs"));
        if (item) this.changes.fire(item);
    }

    dispose(): void {
        for (const binding of this.bindings.splice(0)) binding.dispose();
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
            basename(vscode.Uri.parse(change.root).fsPath) || change.root, { root: change.root }, vscode.TreeItemCollapsibleState.Expanded);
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
            const kind = section.kind === "projectStoryboards" ? "STORYBOARDS" :
                section.kind === "projectArtefacts" ? "RESULTS" : section.selection.section?.toUpperCase();
            if (!change.sections.some(changed => changed === kind)) continue;
            for (const [pending, read] of this.reads) {
                if (pending === section || (pending.kind === "next" && pending.selection === section.selection)) read.cancel();
            }
            this.changes.fire(section);
        }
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
        return new Set([...Object.keys(project.declaredModules ?? {}), ...project.targets.map(target => target.ref.module)]);
    }

    private modules(project: ProjectSnapshot, parent?: string): ProjectTreeItem[] {
        const { root } = project.workspace;
        const ids = this.moduleIds(project);
        return [...ids].filter(module => moduleParent(module, ids) === parent).map(module => {
            const item = new ProjectTreeItem("module", treeId(root, module), module === ":" ? "Root module" : module,
                { root, module }, vscode.TreeItemCollapsibleState.Expanded);
            const resource = project.declaredModules?.[module] ?? project.targets.find(target => target.ref.module === module)?.ref.moduleRoot;
            if (resource) item.resourceUri = vscode.Uri.parse(resource);
            item.iconPath = new vscode.ThemeIcon("package");
            item.tooltip = `${root}\nModule ${module} · ${dialectLabel(project.dialect)}`;
            return item;
        });
    }

    private target(project: ProjectSnapshot, { ref, kind, gameTarget, buildActions }: TargetModel, game = false): ProjectTreeItem {
        const root = project.workspace.root;
        const item = new ProjectTreeItem("target", treeId(root, ref.module, ref.target, game ? "game" : undefined),
            game && gameTarget ? gameTarget.target.targetId.split(":").at(-1) || ref.target : ref.target,
            { root, module: ref.module, target: ref }, vscode.TreeItemCollapsibleState.Collapsed, undefined, game);
        const active = project.active?.module === ref.module && project.active.target === ref.target;
        item.description = [game ? gameTarget?.target.role : kind, active ? "Selected" : undefined].filter(Boolean).join(" · ");
        item.tooltip = `${root}\n${ref.module} · ${ref.target} · ${dialectLabel(ref.dialect)}`;
        item.iconPath = new vscode.ThemeIcon("target");
        item.command = { command: "sarga.selectTarget", title: "Select Sarga Target", arguments: [item] };
        if (game) item.children.push(...this.gameEntries(item, buildActions.flatMap(action => action.native?.entryIds ?? [])));
        return item;
    }

    private gameEntries(item: ProjectTreeItem, entries: readonly string[]): ProjectTreeItem[] {
        return [...new Set(entries)].map(id => {
            const entry = new ProjectTreeItem("gameEntry", treeId(item.id, id), id.split(":").at(-1) || id, item.selection);
            entry.iconPath = new vscode.ThemeIcon("play");
            return entry;
        });
    }

    private categories(item: ProjectTreeItem): ProjectTreeItem[] {
        const target = item.selection.target;
        if (!target) return [];
        return (Object.keys(inventorySections) as InventorySection[]).map(section => {
            const id = this.sectionId(target, section);
            const previous = this.sections.get(id);
            if (previous) return previous;
            const category = new ProjectTreeItem("section", id, inventorySections[section], { ...item.selection, section },
                vscode.TreeItemCollapsibleState.Collapsed);
            this.sections.set(id, category);
            return category;
        });
    }

    private async contents(item: ProjectTreeItem, project?: ProjectSnapshot): Promise<ProjectTreeItem[]> {
        const { target, section } = item.selection;
        if (!target || !section || !this.current(item, project)) return [];
        const cancellation = new vscode.CancellationTokenSource();
        this.reads.get(item)?.cancel();
        this.reads.set(item, cancellation);
        try {
            const result = await this.inventory.read(section, target, item.page?.cursor, cancellation.token);
            if (cancellation.token.isCancellationRequested) return [];
            const previous = item.page?.previous ?? [];
            const next = result.next ?? undefined;
            if ((item.page && item.page.revision !== result.revision) || (next && previous.includes(next))) {
                const firstPage = this.sections.get(this.sectionId(target, section));
                if (firstPage) this.changes.fire(firstPage);
                return [];
            }
            const entries = result.items.map(entry => this.entry(item, entry));
            if (next) entries.push(new ProjectTreeItem("next", treeId(this.sectionId(target, section), result.revision, next), "More",
                item.selection, vscode.TreeItemCollapsibleState.Collapsed,
                { cursor: next, revision: result.revision, previous: [...previous, next] }));
            return entries.length ? entries : [this.notice(item, section === "runs" ? "No active runs" : "No items")];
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

    private projectAction(parent: ProjectTreeItem, title: string, command: string, icon: string): ProjectTreeItem {
        const item = new ProjectTreeItem("entry", treeId(parent.id, command), title, parent.selection);
        item.contextValue = "sarga.summary";
        item.iconPath = new vscode.ThemeIcon(icon);
        item.command = { command, title, arguments: [vscode.Uri.parse(parent.selection.root)] };
        return item;
    }

    private projectSection(parent: ProjectTreeItem, kind: "projectStoryboards" | "projectArtefacts", title: string, icon: string) {
        const id = treeId(parent.id, kind);
        const previous = this.sections.get(id);
        if (previous) return previous;
        const item = new ProjectTreeItem(kind, id, title, parent.selection, vscode.TreeItemCollapsibleState.Collapsed);
        item.iconPath = new vscode.ThemeIcon(icon);
        this.sections.set(id, item);
        return item;
    }

    private outputItem(parent: ProjectTreeItem, id: string, title: string, command: string, ref: PresentationBoardRef | ArtefactRef) {
        const item = new ProjectTreeItem("entry", treeId(parent.id, id), title, parent.selection);
        item.contextValue = "sarga.summary";
        item.command = { command, title, arguments: [parent.selection.root, ref] };
        return item;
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
        read: (token: vscode.CancellationToken) => Promise<ProjectTreeItem[]>): Promise<ProjectTreeItem[]> {
        const cancellation = new vscode.CancellationTokenSource();
        this.reads.get(item)?.cancel();
        this.reads.set(item, cancellation);
        try {
            const entries = await read(cancellation.token);
            if (cancellation.token.isCancellationRequested) return [];
            return entries.length ? entries : [this.notice(item, "No items")];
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

    private sectionId(target: TargetRef, section: InventorySection): string {
        return treeId(target.workspace.root, target.module, target.target, section);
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

function moduleParent(module: string, ids: ReadonlySet<string>): string | undefined {
    if (module === ":") return undefined;
    for (let index = module.lastIndexOf(":"); index > 0; index = module.lastIndexOf(":", index - 1)) {
        const parent = module.slice(0, index);
        if (ids.has(parent)) return parent;
    }
    return ids.has(":") ? ":" : undefined;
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
