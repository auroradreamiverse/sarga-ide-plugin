import { basename } from "node:path";
import * as vscode from "vscode";
import { inventorySections, ProjectTreeInventory } from "./ProjectTreeInventory";
import type { InventoryEntry, InventorySection } from "./ProjectTreeInventory";
import type { ProjectChange, ProjectSnapshot, TargetModel, TargetRef } from "./SargaProtocol";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";

type TreeKind = "project" | "module" | "target" | "section" | "entry" | "next" | "notice";

export interface ProjectTreeSelection {
    readonly root: string;
    readonly module?: string;
    readonly target?: TargetRef;
    readonly section?: InventorySection;
    readonly entry?: InventoryEntry;
}

interface InventoryPosition {
    readonly cursor: string;
    readonly revision: string;
    readonly previous: readonly string[];
}

export class ProjectTreeItem extends vscode.TreeItem {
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
    private readonly sections = new Map<string, ProjectTreeItem>();
    private readonly reads = new Map<ProjectTreeItem, vscode.CancellationTokenSource>();
    private readonly bindings: vscode.Disposable[] = [];

    constructor(private readonly source: Pick<VsCodeSourceFeatures, "onProjectChanged">,
        private readonly inventory: ProjectTreeInventory) {}

    bind(): void {
        const view = vscode.window.createTreeView("sarga.projects", { treeDataProvider: this, showCollapseAll: true });
        this.bindings.push(view,
            this.source.onProjectChanged(change => this.projectChanged(change)),
            vscode.commands.registerCommand("sarga.refreshInventory", () => this.refresh()),
        );
    }

    getTreeItem(item: ProjectTreeItem): vscode.TreeItem {
        return item;
    }

    async getChildren(item?: ProjectTreeItem): Promise<ProjectTreeItem[]> {
        if (!item) return [...this.projects.values()].map(project => project.item);
        const record = this.projects.get(item.selection.root);
        if (!record) return [];
        const { change } = record;
        const project = change.project;
        const presentation = change.presentation ?? project?.presentation;
        switch (item.kind) {
            case "project": {
                const modules = project ? this.modules(project) : [];
                const problems = change.diagnostics.map(diagnostic => this.notice(item, diagnostic.message, diagnostic.code));
                const storyboards = presentation ? [this.presentationGallery(item)] : [];
                const entries = [...storyboards, ...modules, ...problems];
                return entries.length ? entries : [this.notice(item, "No declared modules or targets")];
            }
            case "module": {
                if (!project) return [];
                const targets = project.targets.filter(target => target.ref.module === item.selection.module);
                return targets.length ? targets.map(target => this.target(project, target)) : [this.notice(item, "No declared targets")];
            }
            case "target":
                return this.categories(item).filter(child => !presentation || child.selection.section !== "storyboards");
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
    }

    private projectChanged(change: ProjectChange): void {
        const previous = this.projects.get(change.root);
        if (!change.project && !change.presentation && !change.diagnostics.length) {
            if (this.projects.delete(change.root)) {
                this.invalidate(change.root);
                this.changes.fire(undefined);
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
        this.invalidate(change.root);
        this.changes.fire(previous?.item);
    }

    private modules(project: ProjectSnapshot): ProjectTreeItem[] {
        const { root } = project.workspace;
        const moduleIds = new Set([...Object.keys(project.declaredModules ?? {}), ...project.targets.map(target => target.ref.module)]);
        return [...moduleIds].map(module => {
            const item = new ProjectTreeItem("module", treeId(root, module), module === ":" ? "Root module" : module,
                { root, module }, vscode.TreeItemCollapsibleState.Expanded);
            const resource = project.declaredModules?.[module] ?? project.targets.find(target => target.ref.module === module)?.ref.moduleRoot;
            if (resource) item.resourceUri = vscode.Uri.parse(resource);
            item.iconPath = new vscode.ThemeIcon("package");
            item.tooltip = `${root}\nModule ${module} · ${dialectLabel(project.dialect)}`;
            return item;
        });
    }

    private target(project: ProjectSnapshot, { ref, kind }: TargetModel): ProjectTreeItem {
        const root = project.workspace.root;
        const item = new ProjectTreeItem("target", treeId(root, ref.module, ref.target), ref.target,
            { root, module: ref.module, target: ref }, vscode.TreeItemCollapsibleState.Collapsed);
        const active = project.active?.module === ref.module && project.active.target === ref.target;
        item.description = [kind, active ? "Selected" : undefined].filter(Boolean).join(" · ");
        item.tooltip = `${root}\n${ref.module} · ${ref.target} · ${dialectLabel(ref.dialect)}`;
        item.iconPath = new vscode.ThemeIcon("target");
        item.command = { command: "sarga.selectTarget", title: "Select Sarga Target", arguments: [item] };
        return item;
    }

    private categories(item: ProjectTreeItem): ProjectTreeItem[] {
        const target = item.selection.target;
        if (!target) return [];
        return (Object.keys(inventorySections) as InventorySection[]).map(section => {
            const id = this.sectionId(target, section);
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

    private presentationGallery(parent: ProjectTreeItem): ProjectTreeItem {
        const item = new ProjectTreeItem("entry", treeId(parent.id, "presentation"), "View Storyboards", parent.selection);
        item.contextValue = "sarga.summary";
        item.iconPath = new vscode.ThemeIcon("preview");
        item.command = {
            command: "sarga.openStoryboard", title: "View Storyboards", arguments: [vscode.Uri.parse(parent.selection.root)],
        };
        return item;
    }

    private sectionId(target: TargetRef, section: InventorySection): string {
        return treeId(target.workspace.root, target.module, target.target, section);
    }

    private refresh(): void {
        this.invalidate();
        this.changes.fire(undefined);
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
