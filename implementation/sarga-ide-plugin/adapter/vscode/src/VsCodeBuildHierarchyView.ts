import { randomUUID } from "node:crypto";
import * as vscode from "vscode";
import { buildItemLabels, buildItemTitle, type BuildHierarchyItem } from "./BuildHierarchyProtocol";
import { escapeHtml } from "./ReadOnlyViews";
import type { WorkspaceRef } from "./SargaProtocol";

export class VsCodeBuildHierarchyView implements vscode.Disposable {
    private panel?: vscode.WebviewPanel;
    private scope?: { workspace: WorkspaceRef; items: ReadonlyMap<string, BuildHierarchyItem>; item: BuildHierarchyItem };

    constructor(private readonly isCurrent: (workspace: WorkspaceRef) => boolean,
        private readonly openMeasurement: (workspace: WorkspaceRef, item: BuildHierarchyItem, input: string) => Promise<void>) {}

    open(workspace: WorkspaceRef, items: ReadonlyMap<string, BuildHierarchyItem>, item: BuildHierarchyItem, label = buildItemTitle(item)): void {
        if (!this.isCurrent(workspace)) return;
        this.scope = { workspace, items, item };
        this.panel ??= this.createPanel(label);
        this.panel.title = label;
        this.panel.webview.html = hierarchyMarkup(item, items, label);
        this.panel.reveal();
    }

    private createPanel(title: string): vscode.WebviewPanel {
        const panel = vscode.window.createWebviewPanel("sarga.buildHierarchy", title, vscode.ViewColumn.Active, {
            enableScripts: true,
            localResourceRoots: [],
        });
        const messages = panel.webview.onDidReceiveMessage(async (message: { itemId?: string; measurement?: string }) => {
            const scope = this.scope;
            if (!scope || !this.isCurrent(scope.workspace)) return;
            if (message.measurement && scope.item.measurementInputs?.includes(message.measurement)) {
                await this.openMeasurement(scope.workspace, scope.item, message.measurement);
            } else if (message.itemId && [...scope.item.uses, ...scope.item.usedBy].includes(message.itemId)) {
                const item = scope.items.get(message.itemId);
                if (item) this.open(scope.workspace, scope.items, item);
            }
        });
        panel.onDidDispose(() => { this.panel = undefined; this.scope = undefined; messages.dispose(); });
        return panel;
    }

    dispose(): void { this.panel?.dispose(); }
}

function hierarchyMarkup(item: BuildHierarchyItem, items: ReadonlyMap<string, BuildHierarchyItem>, title: string): string {
    const nonce = randomUUID();
    const rows = (ids: readonly string[]) => ids.map(id => {
        const related = items.get(id);
        return related ? `<tr><td><button type="button" data-item="${escapeHtml(id)}">${escapeHtml(buildItemTitle(related))}</button></td>
<td>${buildItemLabels[related.kind]}</td></tr>` : "";
    }).join("");
    const relationships = (label: string, ids: readonly string[]) => `<section><h2>${label}</h2>${ids.length ?
        `<table><thead><tr><th>Item</th><th>Kind</th></tr></thead><tbody>${rows(ids)}</tbody></table>` :
        "<p>None declared</p>"}</section>`;
    const label = escapeHtml(title);
    const measurements = (item.measurementInputs ?? []).map(input =>
        `<button type="button" data-measurement="${escapeHtml(input)}">${escapeHtml(input.split("/").at(-2) ?? input)}</button>`);
    return `<!doctype html>
<html lang="en"><head><meta charset="UTF-8"><meta http-equiv="Content-Security-Policy"
content="default-src 'none'; script-src 'nonce-${nonce}'; style-src 'nonce-${nonce}'"><style nonce="${nonce}">
body { margin: 20px; color: var(--vscode-editor-foreground); background: var(--vscode-editor-background); font: var(--vscode-font-size) var(--vscode-font-family); }
h1 { margin: 6px 0 16px; }
h2 { font-size: 15px; margin: 0 0 10px; }
section { border: 1px solid var(--vscode-panel-border); border-radius: 5px; background: var(--vscode-sideBar-background); padding: 14px; }
.links { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 12px; margin-bottom: 12px; }
table { width: 100%; text-align: left; border-collapse: collapse; }
td, th { border-top: 1px solid var(--vscode-panel-border); padding: 6px; }
dt { color: var(--vscode-descriptionForeground); }
dd { margin: 0 0 10px; overflow-wrap: anywhere; }
button { padding: 0; border: 0; background: transparent; color: var(--vscode-textLink-foreground); cursor: pointer; font: inherit; text-align: left; }
button:focus-visible { outline: 1px solid var(--vscode-focusBorder); }
</style></head>
<body><p>${buildItemLabels[item.kind]}</p><h1>${label}</h1>
<div class="links">${relationships("Uses", item.uses)}${relationships("Used by", item.usedBy)}</div>
<section><h2>Declaration</h2><dl><dt>Selector</dt><dd>${escapeHtml(item.selector)}</dd>
${item.targetId ? `<dt>Owning target</dt><dd>${escapeHtml(item.targetId)}</dd>` : ""}
${item.source || item.sourceType ? `<dt>Source</dt><dd>${escapeHtml(item.sourceType ?? vscode.Uri.parse(item.source!).fsPath)}</dd>` : ""}
${item.outputs.length ? `<dt>Outputs</dt><dd>${item.outputs.map(escapeHtml).join(", ")}</dd>` : ""}</dl></section>
${measurements.length ? `<section><h2>Measurements</h2>${measurements.map(link => `<p>${link}</p>`).join("")}</section>` : ""}
<script nonce="${nonce}">const host = acquireVsCodeApi();
document.addEventListener("click", event => {
    const link = event.target.closest("button");
    if (link?.dataset.item) host.postMessage({ itemId: link.dataset.item });
    if (link?.dataset.measurement) host.postMessage({ measurement: link.dataset.measurement });
});</script></body></html>`;
}
