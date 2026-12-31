import { randomUUID } from "node:crypto";
import * as vscode from "vscode";
import type { SidebarContext, SidebarEvent, SidebarRow, SidebarUpdate } from "./ProjectSidebarProtocol";
import { projectItemCommands, type ProjectItemCommand } from "./ProjectItemMenu";
import { escapeHtml } from "./ReadOnlyViews";
import type { WorkspaceRef } from "./SargaProtocol";
import type { ProjectTreeItem, VsCodeProjectTree } from "./VsCodeProjectTree";

export class VsCodeProjectSidebar implements vscode.WebviewViewProvider, vscode.Disposable {
    private readonly rows = new Map<string, ProjectTreeItem>();
    private readonly children = new Map<string, Set<string>>();
    private readonly requests = new Map<string, number>();
    private requestId = 0;
    private readonly bindings: vscode.Disposable[] = [];
    private view?: vscode.WebviewView;
    private ready = false;
    private revision = 0;
    private revealed?: { path: readonly string[]; select: boolean };

    constructor(private readonly extension: vscode.Uri, private readonly tree: VsCodeProjectTree,
        private readonly openNewModule?: (workspace: WorkspaceRef, label: string) => Promise<void>,
        private readonly runItemAction?: (item: ProjectTreeItem, action: ProjectItemCommand) => Promise<void>) {}

    register(): vscode.Disposable {
        const subscriptions = [
            vscode.window.registerWebviewViewProvider("sarga.projects", this),
            this.tree.onDidChangeTreeData(item => {
                if (!item || item.kind === "project") void this.publish();
                else this.invalidate(item);
            }),
            this.tree.onDidChangeProjects(() => {
                if (this.ready) this.post({ type: "choices", revision: this.revision, choices: this.tree.choices() });
            }),
            vscode.commands.registerCommand("sarga.collapseProjectTree", () => this.post({ type: "collapse", revision: this.revision })),
            vscode.commands.registerCommand("sarga.projectViewActions", (context: SidebarContext) => {
                const item = this.item(context?.sargaRevision, context?.sargaRow);
                if (item && actionable(item) && !this.tree.itemActions(item).length) {
                    return vscode.commands.executeCommand("sarga.resourceActions", item);
                }
            }),
            ...projectItemCommands.map(action => vscode.commands.registerCommand(`sarga.projectItem.${action}`,
                (context: SidebarContext) => this.invokeItemAction(context, action))),
        ];
        return { dispose: () => subscriptions.forEach(subscription => subscription.dispose()) };
    }

    resolveWebviewView(view: vscode.WebviewView): void {
        this.disposeView();
        this.view = view;
        const client = vscode.Uri.joinPath(this.extension, "out", "src", "webview");
        const icons = vscode.Uri.joinPath(this.extension, "node_modules", "@vscode", "codicons", "dist");
        view.webview.options = { enableScripts: true, localResourceRoots: [client, icons] };
        this.bindings.push(
            view.webview.onDidReceiveMessage((event: SidebarEvent) => void this.receive(event)),
            view.onDidDispose(() => this.disposeView()),
        );
        const script = view.webview.asWebviewUri(vscode.Uri.joinPath(client, "project-sidebar.js"));
        const style = view.webview.asWebviewUri(vscode.Uri.joinPath(icons, "codicon.css"));
        view.webview.html = sidebarHtml(view.webview.cspSource, script.toString(), style.toString());
    }

    reveal(item: ProjectTreeItem): void {
        if (item.id) this.revealPath([item.id], false);
    }

    revealPath(path: readonly string[], select = true): void {
        this.revealed = { path, select };
        this.view?.show(true);
        void this.publish();
    }

    dispose(): void { this.disposeView(); }

    private disposeView(): void {
        for (const binding of this.bindings.splice(0)) binding.dispose();
        this.ready = false;
        this.view = undefined;
        this.revision++;
        this.rows.clear();
        this.children.clear();
        this.requests.clear();
    }

    private async publish(): Promise<void> {
        if (!this.ready) return;
        const revision = ++this.revision;
        const root = this.tree.activeRoot;
        this.rows.clear();
        this.children.clear();
        this.requests.clear();
        const [project] = await this.tree.getChildren();
        const rows = project ? await this.tree.getChildren(project) : [];
        if (revision !== this.revision) return;
        if (project?.id) this.rows.set(project.id, project);
        this.post({ type: "project", revision, root, choices: this.tree.choices(), rows: this.describe(rows), project: project?.id,
            canAddModule: !!this.openNewModule && !!this.tree.activeWorkspace,
            projectActions: project && this.tree.itemActions(project) });
        const reveal = this.revealed;
        if (reveal?.path[0] && this.rows.has(reveal.path[0])) this.post({ type: "reveal", revision, ...reveal });
        this.revealed = undefined;
    }

    private item(revision?: number, id?: string): ProjectTreeItem | undefined {
        const item = revision === this.revision && id ? this.rows.get(id) : undefined;
        return item && item.selection.root === this.tree.activeRoot ? item : undefined;
    }

    private async receive(event?: SidebarEvent): Promise<void> {
        if (event?.type === "ready") {
            this.ready = true;
            await this.publish();
        } else if (event?.type === "select" && event.revision === this.revision) {
            this.tree.select(event.root);
        } else if (event?.type === "newModule") {
            const workspace = this.tree.activeWorkspace;
            if (!workspace || !this.openNewModule || event.revision !== this.revision || event.root !== workspace.root) return;
            const label = this.tree.choices().find(choice => choice.root === workspace.root)?.label ?? workspace.id;
            try {
                await this.openNewModule(workspace, label);
            } catch (failure) {
                await vscode.window.showErrorMessage(failure instanceof Error ? failure.message : String(failure));
            }
        } else if (event?.type === "expand" || event?.type === "open") {
            const item = this.item(event.revision, event.id);
            if (!item) return;
            if (event.type === "expand") {
                if (item.collapsibleState === vscode.TreeItemCollapsibleState.None) return;
                const request = ++this.requestId;
                this.requests.set(event.id, request);
                const children = await this.tree.getChildren(item);
                if (this.item(event.revision, event.id) === item && this.requests.get(event.id) === request) {
                    this.discardChildren(event.id);
                    const rows = this.describe(children, event.id);
                    this.post({ type: "children", revision: event.revision, id: event.id, rows });
                }
            } else if (item.command) {
                try {
                    await vscode.commands.executeCommand(item.command.command, ...item.command.arguments ?? []);
                } catch (failure) {
                    await vscode.window.showErrorMessage(failure instanceof Error ? failure.message : String(failure));
                }
            }
        }
    }

    private async invokeItemAction(context: SidebarContext, action: ProjectItemCommand): Promise<void> {
        const item = this.item(context?.sargaRevision, context?.sargaRow);
        if (!item || !this.tree.itemActions(item).includes(action)) return;
        try {
            const problem = this.tree.itemActionProblem(item, action);
            if (problem) throw new Error(problem);
            await this.runItemAction?.(item, action);
        } catch (failure) {
            await vscode.window.showErrorMessage(failure instanceof Error ? failure.message : String(failure));
        }
    }

    private invalidate(item: ProjectTreeItem): void {
        const id = item.id;
        if (!id || this.item(this.revision, id) !== item) return;
        this.requests.delete(id);
        this.discardChildren(id);
        this.post({ type: "invalidate", revision: this.revision, id });
    }

    private discardChildren(id: string): void {
        for (const child of this.children.get(id) ?? []) {
            this.discardChildren(child);
            this.requests.delete(child);
            this.rows.delete(child);
        }
        this.children.delete(id);
    }

    private describe(items: readonly ProjectTreeItem[], parent?: string): SidebarRow[] {
        const rows = items.flatMap(item => {
            if (!item.id) return [];
            this.rows.set(item.id, item);
            const actions = this.tree.itemActions(item);
            const blocked = actions.map(action => [action, this.tree.itemActionProblem(item, action)] as const)
                .filter(row => !!row[1]);
            const tooltip = [item.tooltip, ...new Set(blocked.map(row => row[1]))].filter(Boolean).join("\n");
            return [{
                id: item.id,
                label: typeof item.label === "string" ? item.label : item.label?.label ?? "",
                description: typeof item.description === "string" ? item.description : undefined,
                tooltip: tooltip || undefined,
                icon: item.iconPath instanceof vscode.ThemeIcon ? item.iconPath.id : undefined,
                expandable: item.collapsibleState !== vscode.TreeItemCollapsibleState.None,
                paged: item.kind === "next",
                expanded: item.collapsibleState === vscode.TreeItemCollapsibleState.Expanded,
                openable: !!item.command,
                actionable: actionable(item),
                actions,
                blockedActions: blocked.map(row => row[0]),
            }];
        });
        if (parent) this.children.set(parent, new Set(rows.map(row => row.id)));
        return rows;
    }

    private post(update: SidebarUpdate): void { void this.view?.webview.postMessage(update); }
}

function actionable(item: ProjectTreeItem): boolean {
    return item.contextValue === "sarga.project" || item.contextValue === "sarga.module" ||
        item.contextValue === "sarga.target" || item.contextValue === "sarga.entry";
}

function sidebarHtml(source: string, script: string, style: string): string {
    const nonce = randomUUID();
    return `<!doctype html>
<html lang="en"><head><meta charset="UTF-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-${nonce}'; style-src 'nonce-${nonce}' ${source}; font-src ${source}">
<link rel="stylesheet" href="${escapeHtml(style)}">
<style nonce="${nonce}">
body { margin: 0; padding: 0; color: var(--vscode-sideBar-foreground, var(--vscode-foreground));
    background: var(--vscode-sideBar-background); font: var(--vscode-font-size) var(--vscode-font-family); }
header { position: sticky; top: 0; z-index: 1; background: var(--vscode-sideBar-background); padding: 4px 10px 8px;
    display: flex; align-items: center; gap: 5px; }
header select { min-width: 0; }
#new-module { display: grid; place-items: center; flex: 0 0 24px; height: 24px; padding: 0; border: 0; border-radius: 4px;
    background: transparent; color: var(--vscode-icon-foreground); cursor: pointer; }
#new-module:hover:not(:disabled) { background: var(--vscode-toolbar-hoverBackground); }
#new-module:focus-visible { outline: 1px solid var(--vscode-focusBorder); }
#new-module:disabled { opacity: .45; cursor: default; }
select { width: 100%; min-height: 24px; padding: 2px 6px; border-radius: 3px; font: inherit;
    border: 1px solid var(--vscode-dropdown-border, var(--vscode-contrastBorder, transparent));
    color: var(--vscode-dropdown-foreground); background: var(--vscode-dropdown-background);
    color-scheme: light dark; }
select:focus-visible { outline: 1px solid var(--vscode-focusBorder); outline-offset: -1px; }
[role="tree"], [role="group"] { margin: 0; padding: 0; list-style: none; }
.tree-row { display: flex; align-items: center; gap: 4px; min-height: 22px; white-space: nowrap;
    padding-inline: calc(6px + 12px * var(--depth, 0)) 6px; cursor: default; }
.tree-row:hover { background: var(--vscode-list-hoverBackground); color: var(--vscode-list-hoverForeground); }
.tree-row[aria-selected="true"] { background: var(--vscode-list-inactiveSelectionBackground);
    color: var(--vscode-list-inactiveSelectionForeground); }
.tree-row:focus-visible { outline: 1px solid var(--vscode-focusBorder); outline-offset: -1px; }
.tree-row .codicon { flex: 0 0 16px; }
.tree-row .summary { overflow: hidden; text-overflow: ellipsis; }
.tree-row small { margin-inline-start: 4px; color: var(--vscode-descriptionForeground); font-size: inherit; }
#empty { padding: 0 12px; }
</style></head><body>
<header><select id="projects" aria-label="Sarga project" disabled></select>
<button type="button" id="new-module" title="New Module" aria-label="New Module" disabled>
<span class="codicon codicon-new-folder" aria-hidden="true"></span></button></header>
<p id="empty" role="status">No Sarga projects</p>
<ul id="items" role="tree" aria-label="Project items"></ul>
<script nonce="${nonce}" src="${escapeHtml(script)}"></script></body></html>`;
}
