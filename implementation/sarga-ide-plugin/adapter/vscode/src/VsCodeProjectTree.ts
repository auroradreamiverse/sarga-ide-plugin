import { basename, dirname, resolve } from "node:path";
import * as vscode from "vscode";
import { inventorySections, ProjectTreeInventory } from "./ProjectTreeInventory";
import type { InventoryEntry, InventorySection } from "./ProjectTreeInventory";
import type { ArtefactRef, ProjectChange, ProjectSnapshot, TargetModel, TargetRef, WorkspaceRef } from "./SargaProtocol";
import type { PresentationBoardRef, StoryboardView } from "./CreativeProtocol";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";

type TreeKind = "picker" | "projectOption" | "project" | "group" | "module" | "target" | "section" | "entry" | "next" | "notice" |
    "projectStoryboards" | "projectArtefacts" | "storyboardBranch";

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
        readonly page?: InventoryPosition) {
        super(label, collapsibleState);
        this.id = id;
        this.contextValue = `sarga.${kind}`;
    }
}

/** Maintains the workspace tree and cancels reads for replaced or detached projects. */
export class VsCodeProjectTree implements vscode.TreeDataProvider<ProjectTreeItem>, vscode.Disposable {
    private readonly changes = new vscode.EventEmitter<ProjectTreeItem | undefined>();
    readonly onDidChangeTreeData = this.changes.event;
    private readonly projects = new Map<string, { change: ProjectChange; item: ProjectTreeItem }>();
    private selectedRoot?: string;
    private picker?: ProjectTreeItem;
    private pickerExpanded = false;
    private pickerRevision = 0;
    private readonly sections = new Map<string, ProjectTreeItem>();
    private readonly reads = new Map<ProjectTreeItem, vscode.CancellationTokenSource>();
    private readonly bindings: vscode.Disposable[] = [];

    constructor(private readonly source: Pick<VsCodeSourceFeatures, "onProjectChanged">,
        private readonly inventory: ProjectTreeInventory, private readonly outputs: ProjectOutputs) {}

    bind(): void {
        const view = vscode.window.createTreeView("sarga.projects", { treeDataProvider: this, showCollapseAll: true });
        this.bindings.push(view,
            this.source.onProjectChanged(change => this.projectChanged(change)),
            vscode.commands.registerCommand("sarga.refreshInventory", () => this.refresh()),
            view.onDidExpandElement(({ element }) => {
                if (element === this.picker) this.pickerExpanded = true;
            }),
            view.onDidCollapseElement(({ element }) => {
                if (element === this.picker) this.pickerExpanded = false;
            }),
            vscode.commands.registerCommand("sarga.toggleProjectPicker", async (item: ProjectTreeItem) => {
                if (item !== this.picker) return;
                if (!this.pickerExpanded) {
                    await view.reveal(item, { expand: true, select: false, focus: false });
                } else {
                    this.resetPicker();
                    this.changes.fire(undefined);
                    const [current] = await this.getChildren();
                    if (current) await view.reveal(current, { select: true, focus: true });
                }
            }),
            vscode.commands.registerCommand("sarga.selectProject", async (item: ProjectTreeItem) => {
                if (!(item instanceof ProjectTreeItem) || item.kind !== "projectOption" || !this.projects.has(item.selection.root)) return;
                this.selectProject(item.selection.root);
                const [current] = await this.getChildren();
                if (current) await view.reveal(current, { select: true, focus: true });
            }),
            vscode.commands.registerCommand("sarga.revealStoryboardSection", async (root: string) => {
                const key = [...this.projects.keys()].find(path => resolve(vscode.Uri.parse(path).fsPath) === resolve(vscode.Uri.parse(root).fsPath));
                if (!key) return;
                const current = this.projects.get(key)?.item;
                if (!current) return;
                if (this.selectedRoot !== key) this.selectProject(key);
                const section = (await this.getChildren(current)).find(child => child.kind === "projectStoryboards");
                if (section) await view.reveal(section, { select: false, focus: false, expand: true });
            }),
            vscode.commands.registerCommand("sarga.openProjectBoard", (root: string, ref: PresentationBoardRef) =>
                this.openOutput(root, () => this.outputs.openBoard(ref))),
            vscode.commands.registerCommand("sarga.openProjectArtefact", (root: string, ref: ArtefactRef) =>
                this.openOutput(root, () => this.outputs.openArtefact(ref))),
            vscode.commands.registerCommand("sarga.sidebar.open", (item: ProjectTreeItem) => {
                if (item instanceof ProjectTreeItem && item.contextValue === "sarga.output" &&
                    item.command && item.selection.root === this.selectedRoot) {
                    return vscode.commands.executeCommand(item.command.command, ...(item.command.arguments ?? []));
                }
            }),
            vscode.commands.registerCommand("sarga.sidebar.gallery", (item: ProjectTreeItem) =>
                item?.kind === "projectStoryboards" && this.openOutput(item.selection.root, async () => {
                    await vscode.commands.executeCommand("sarga.openStoryboard", vscode.Uri.parse(item.selection.root));
                })),
        );
    }

    getTreeItem(item: ProjectTreeItem): vscode.TreeItem {
        return item;
    }

    getParent(item: ProjectTreeItem): ProjectTreeItem | undefined {
        if (item.kind === "projectOption") return this.picker;
        return item.kind === "projectStoryboards" && this.projects.size === 1
            ? this.projects.get(item.selection.root)?.item : undefined;
    }

    async getChildren(item?: ProjectTreeItem): Promise<ProjectTreeItem[]> {
        if (!item) {
            const selected = this.selectedRoot && this.projects.get(this.selectedRoot);
            if (!selected) return [];
            return this.projects.size === 1 ? [selected.item] :
                [this.projectPicker(selected.item), ...this.projectChildren(selected.item, selected.change)];
        }
        const record = this.projects.get(item.selection.root);
        if (!record) return [];
        const { change } = record;
        const project = change.project;
        const presentation = change.presentation ?? project?.presentation;
        switch (item.kind) {
            case "picker":
                return item === this.picker ? this.projectOptions() : [];
            case "project":
                return this.projectChildren(item, change);
            case "projectStoryboards":
                return presentation ? this.projectContents(item, async token =>
                    this.storyboardTree(item, await this.outputs.storyboards(presentation.workspace, token))) : [];
            case "storyboardBranch":
            case "group":
            case "module":
            case "target":
                return item.children;
            case "projectArtefacts":
                return project ? this.projectContents(item, async token =>
                    (await this.outputs.artefacts(project.workspace, token)).map(ref =>
                        this.outputItem(item, treeId(ref.receiptId, ref.uri), basename(vscode.Uri.parse(ref.uri).path) || ref.format,
                            "sarga.openProjectArtefact", ref))) : [];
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

    private projectChildren(item: ProjectTreeItem, change: ProjectChange): ProjectTreeItem[] {
        if (item.children.length) return item.children;
        const presentation = change.presentation ?? change.project?.presentation;
        const problems = change.diagnostics.map(diagnostic => this.notice(item, diagnostic.message, diagnostic.code));
        const entries = [...this.projectSections(item, change.project, !!presentation), ...problems];
        item.children.push(...(entries.length ? entries : [this.notice(item, "No declared modules or targets")]));
        return item.children;
    }

    dispose(): void {
        for (const binding of this.bindings.splice(0)) binding.dispose();
        this.invalidate();
        this.projects.clear();
        this.publishFolderKinds();
        this.changes.dispose();
    }

    private projectChanged(change: ProjectChange): void {
        const previous = this.projects.get(change.root);
        if (!change.project && !change.presentation && !change.diagnostics.length) {
            if (this.projects.delete(change.root)) {
                this.invalidate(change.root);
                if (this.selectedRoot === change.root) {
                    this.selectedRoot = this.projects.keys().next().value;
                    this.resetPicker();
                } else if (this.projects.size <= 1) {
                    this.resetPicker();
                }
                this.publishFolderKinds();
                this.changes.fire(undefined);
            }
            return;
        }
        const item = previous?.item ?? new ProjectTreeItem("project", treeId(change.root),
            basename(vscode.Uri.parse(change.root).fsPath) || change.root, { root: change.root }, vscode.TreeItemCollapsibleState.Expanded);
        item.resourceUri = vscode.Uri.parse(change.root);
        item.iconPath = new vscode.ThemeIcon("root-folder");
        item.description = change.project ? dialectLabel(change.project.dialect) : change.presentation ? "Presentation" : "Project unavailable";
        item.contextValue = change.needsImport ? "sarga.project.import" : change.project ? "sarga.project" : "sarga.presentationProject";
        item.tooltip = change.root;
        this.projects.set(change.root, { change, item });
        this.publishFolderKinds();
        this.selectedRoot ??= change.root;
        this.invalidate(change.root);
        this.changes.fire(previous?.item === item && this.projects.size === 1 ? item : undefined);
    }

    private publishFolderKinds(): void {
        const roots = new Set<string>();
        const modules = new Set<string>();
        const add = (path: string, group: Set<string>) => {
            const uri = vscode.Uri.parse(path);
            group.add(uri.path);
            group.add(uri.fsPath);
        };
        for (const { change } of this.projects.values()) {
            const project = change.project;
            if (!project || change.needsImport) continue;
            add(project.workspace.root, roots);
            for (const [module, path] of Object.entries(project.declaredModules ?? {})) {
                if (module !== ":") add(path, modules);
            }
            for (const { ref } of project.targets) {
                if (ref.module !== ":" && ref.moduleRoot) add(ref.moduleRoot, modules);
            }
        }
        void vscode.commands.executeCommand("setContext", "sarga.projectFolders", [...roots]);
        void vscode.commands.executeCommand("setContext", "sarga.moduleFolders", [...modules]);
    }

    private projectSections(root: ProjectTreeItem, project: ProjectSnapshot | undefined, presentation: boolean): ProjectTreeItem[] {
        const storyboards = this.projectSection(root, presentation ? "projectStoryboards" : "group", "Storyboards", "preview");
        if (!project) return presentation ? [storyboards] : [];
        const components = this.projectSection(root, "group", "Components", "symbol-class");
        const assemblies = this.projectSection(root, "group", "Assemblies", "layers");
        const pipelines = this.projectSection(root, "group", "Pipelines", "type-hierarchy");
        const artefacts = this.projectSection(root, "projectArtefacts", "Artefacts", "package");
        const modules = this.projectSection(root, "group", "Modules", "folder-library");
        const moduleIds = new Set([...Object.keys(project.declaredModules ?? {}), ...project.targets.map(target => target.ref.module)]);
        const branches = new Map<string, ProjectTreeItem>();
        const targets = new Map<string, TargetModel[]>();
        for (const target of project.targets) {
            const siblings = targets.get(target.ref.module) ?? [];
            siblings.push(target);
            targets.set(target.ref.module, siblings);
        }
        for (const module of [...moduleIds].sort()) {
            const parts = module.split(":").filter(Boolean);
            const section = parts[0] === "components" ? components : parts[0] === "assemblies" ? assemblies : modules;
            const path = section === modules ? parts : parts.slice(1);
            const resource = project.declaredModules?.[module] ?? targets.get(module)?.[0]?.ref.moduleRoot;
            const node = this.moduleBranch(section, branches, path.length ? path : [parts.at(-1) ?? "Root module"], module, resource);
            for (const target of targets.get(module) ?? []) {
                const targetNode = this.target(node, project, target);
                for (const kind of ["assets", "results", "tests", "runs"] as const) {
                    targetNode.children.push(this.category(targetNode, target.ref, kind, inventorySections[kind]));
                }
                node.children.push(targetNode);
                const owner = module === ":" ? pipelines : this.moduleBranch(pipelines, branches, parts);
                owner.children.push(this.category(owner, target.ref, "pipelines", target.ref.target.split(":").at(-1) ?? target.ref.target));
                if (!presentation) {
                    const boardOwner = module === ":" ? storyboards : this.moduleBranch(storyboards, branches, parts);
                    boardOwner.children.push(this.category(boardOwner, target.ref, "storyboards", target.ref.target.split(":").at(-1) ?? target.ref.target));
                }
            }
        }
        for (const section of [components, assemblies, pipelines, modules, ...(presentation ? [] : [storyboards])]) {
            if (!section.children.length) section.children.push(this.notice(section, "No items"));
        }
        for (const node of branches.values()) {
            if (node.kind === "module" && !node.children.length) node.children.push(this.notice(node, "No declared targets"));
        }
        return [storyboards, components, assemblies, pipelines, artefacts, modules];
    }

    private moduleBranch(root: ProjectTreeItem, branches: Map<string, ProjectTreeItem>, path: readonly string[],
        module?: string, resource?: string): ProjectTreeItem {
        let parent = root;
        for (const [index, label] of path.entries()) {
            const id = treeId(parent.id, "module", label);
            let node = branches.get(id);
            if (!node) {
                const declared = index === path.length - 1 ? module : undefined;
                node = new ProjectTreeItem(declared === undefined ? "group" : "module", id, label,
                    { ...root.selection, module: declared }, vscode.TreeItemCollapsibleState.Collapsed);
                node.iconPath = new vscode.ThemeIcon(declared === undefined ? "folder" : "package");
                if (declared !== undefined) {
                    if (declared === ":") node.contextValue = "sarga.rootModule";
                    node.tooltip = declared;
                    if (resource) node.resourceUri = vscode.Uri.parse(resource);
                }
                parent.children.push(node);
                branches.set(id, node);
            }
            parent = node;
        }
        return parent;
    }

    private target(parent: ProjectTreeItem, project: ProjectSnapshot, { ref, kind, gameTarget }: TargetModel): ProjectTreeItem {
        const root = project.workspace.root;
        const item = new ProjectTreeItem("target", treeId(parent.id, ref.target), ref.target.split(":").at(-1) ?? ref.target,
            { root, module: ref.module, target: ref }, vscode.TreeItemCollapsibleState.Collapsed);
        const active = project.active?.module === ref.module && project.active.target === ref.target;
        item.description = [kind, active ? "Selected" : undefined].filter(Boolean).join(" · ");
        item.tooltip = `${root}\n${ref.module} · ${ref.target} · ${dialectLabel(ref.dialect)}`;
        item.iconPath = new vscode.ThemeIcon("target");
        if (gameTarget && gameTarget.target.role !== "content") item.contextValue = "sarga.gameTarget";
        item.command = { command: "sarga.selectTarget", title: "Select Sarga Target", arguments: [item] };
        return item;
    }

    private category(parent: ProjectTreeItem, target: TargetRef, section: InventorySection, title: string): ProjectTreeItem {
        const id = this.sectionId(target, section);
        const node = new ProjectTreeItem("section", id, title, { ...parent.selection, module: target.module, target, section },
            vscode.TreeItemCollapsibleState.Collapsed);
        if (section === "pipelines" || section === "storyboards") {
            node.iconPath = new vscode.ThemeIcon("target");
            node.tooltip = `${target.module} · ${target.target}`;
        }
        this.sections.set(id, node);
        return node;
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
                return [this.notice(item, "Refresh Sarga Projects to read the current inventory.")];
            }
            const entries = result.items.map(entry => this.entry(item, entry));
            if (next) entries.push(new ProjectTreeItem("next", treeId(this.sectionId(target, section), next), "More",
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
        const section = parent.selection.section;
        item.contextValue = entry.actionSubject && section ? `sarga.${section}.entry` : "sarga.summary";
        const primary = section && inventoryItemActions[section];
        if (primary && entry.actionSubject) {
            const [action, title, icon] = primary;
            item.command = { command: `sarga.sidebar.${action}`, title, arguments: [item] };
            item.iconPath = new vscode.ThemeIcon(icon);
        }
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

    private projectSection(parent: ProjectTreeItem, kind: "group" | "projectStoryboards" | "projectArtefacts", title: string, icon: string) {
        const item = new ProjectTreeItem(kind, treeId(parent.id, title), title, parent.selection, vscode.TreeItemCollapsibleState.Collapsed);
        item.iconPath = new vscode.ThemeIcon(icon);
        return item;
    }

    private outputItem(parent: ProjectTreeItem, id: string, title: string, command: string, ref: PresentationBoardRef | ArtefactRef) {
        const item = new ProjectTreeItem("entry", treeId(parent.id, id), title, parent.selection);
        const board = command === "sarga.openProjectBoard";
        item.contextValue = "sarga.output";
        item.iconPath = new vscode.ThemeIcon(board ? "preview" : "file-binary");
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

    private projectPicker(project: ProjectTreeItem): ProjectTreeItem {
        const { root } = project.selection;
        const label = basename(vscode.Uri.parse(root).fsPath) || root;
        if (!this.picker) {
            this.picker = new ProjectTreeItem("picker", treeId("sarga-project-picker", String(this.pickerRevision)), label,
                { root }, vscode.TreeItemCollapsibleState.Collapsed);
            this.picker.iconPath = new vscode.ThemeIcon("root-folder");
            this.picker.command = { command: "sarga.toggleProjectPicker", title: "Switch Project", arguments: [this.picker] };
        }
        this.picker.description = project.description;
        this.picker.contextValue = project.contextValue;
        this.picker.tooltip = `Switch project\n${vscode.Uri.parse(root).fsPath}`;
        this.picker.accessibilityInformation = { label: `Switch project. Current project: ${label}` };
        return this.picker;
    }

    private projectOptions(): ProjectTreeItem[] {
        const options = [...this.projects.keys()].sort().map(root => {
            const path = vscode.Uri.parse(root).fsPath;
            return { root, path, label: basename(path) || path };
        });
        const counts = new Map<string, number>();
        for (const { label } of options) counts.set(label, (counts.get(label) ?? 0) + 1);
        return options.map(({ root, path, label }) => {
            const option = new ProjectTreeItem("projectOption", treeId("sarga-project-option", root), label, { root });
            option.iconPath = new vscode.ThemeIcon(root === this.selectedRoot ? "check" : "folder");
            option.tooltip = path;
            option.description = [root === this.selectedRoot ? "Selected" : undefined,
                (counts.get(label) ?? 0) > 1 ? dirname(path) : undefined].filter(Boolean).join(" · ") || undefined;
            option.command = { command: "sarga.selectProject", title: "Open Project", arguments: [option] };
            return option;
        });
    }

    private selectProject(root: string): void {
        if (!this.projects.has(root)) return;
        if (root !== this.selectedRoot) {
            this.invalidate(this.selectedRoot);
            this.selectedRoot = root;
        }
        this.resetPicker();
        this.changes.fire(undefined);
    }

    private resetPicker(): void {
        this.picker = undefined;
        this.pickerExpanded = false;
        this.pickerRevision++;
    }

    private sectionId(target: TargetRef, section: InventorySection): string {
        return treeId(target.workspace.root, target.module, target.target, section);
    }

    private refresh(): void {
        this.invalidate();
        this.changes.fire(undefined);
    }

    private invalidate(root?: string): void {
        for (const [path, { item }] of this.projects) {
            if (!root || path === root) item.children.length = 0;
        }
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

function treeId(...parts: readonly (string | undefined)[]): string {
    return JSON.stringify(parts);
}

const inventoryItemActions: Partial<Record<InventorySection, readonly [string, string, string]>> = {
    pipelines: ["viewPipeline", "View", "type-hierarchy"],
    storyboards: ["openBoard", "Open", "preview"],
    assets: ["inspectItem", "Inspect", "symbol-class"],
    results: ["inspectItem", "Inspect", "file-binary"],
    runs: ["observe", "Observe", "pulse"],
};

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
