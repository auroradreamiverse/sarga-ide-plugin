import { randomUUID } from "node:crypto";
import { posix } from "node:path";
import * as vscode from "vscode";
import { escapeHtml } from "./ReadOnlyViews";
import type { ArtefactRef, ArtefactSummary } from "./SargaProtocol";

export function showSavedArtefacts(
    producer: string, rows: readonly ArtefactSummary[], open: (ref: ArtefactRef) => Promise<void>,
): void {
    const panel = vscode.window.createWebviewPanel("sarga.savedArtefacts", "View Artefacts", vscode.ViewColumn.Active, {
        enableScripts: true, localResourceRoots: [],
    });
    const receive = panel.webview.onDidReceiveMessage(async (message: { row?: unknown }) => {
        if (typeof message?.row !== "number" || !Number.isInteger(message.row)) return;
        const row = rows[message.row];
        if (!row?.ref.receiptId || row.metadata.availability !== "current") return;
        try {
            await open(row.ref);
        } catch (error) {
            void vscode.window.showErrorMessage(error instanceof Error ? error.message : String(error));
        }
    });
    panel.onDidDispose(() => receive.dispose());
    panel.webview.html = savedArtefactMarkup(producer, rows);
}

function savedArtefactMarkup(producer: string, rows: readonly ArtefactSummary[]): string {
    const nonce = randomUUID();
    const contents = rows.map(({ ref, metadata }, index) => {
        const path = vscode.Uri.parse(ref.uri).fsPath;
        const name = escapeHtml(posix.basename(path) || ref.format);
        const stage = metadata.stageId ?? ref.buildEvidence?.stageId;
        const state = metadata.availability ?? "unreported";
        const details = [
            ["Path", path], ["Receipt", ref.receiptId], ["SHA-256", ref.identity], ["Operation", ref.nativeOperationId],
            ["Platform", ref.launch?.platform], ["Role", ref.launch?.roles.join(", ")],
            ["Variant", metadata.variantId ?? ref.launch?.variant], ["Toolchain", metadata.toolchainId ?? ref.buildEvidence?.toolchain],
        ].filter((field): field is [string, string] => !!field[1]);
        const values = details.map(([label, value]) => `<dt>${label}</dt><dd>${escapeHtml(value)}</dd>`).join("");
        const open = state === "current" && ref.receiptId ? `<button data-row="${index}">Open</button>` : "";
        return `<details${index === 0 ? " open" : ""}><summary><span>${name}</span><span>${escapeHtml(ref.format)}</span>
<span>${escapeHtml(stage ?? "Unreported")}</span><span>${escapeHtml(state)}</span></summary><dl>${values}</dl>${open}</details>`;
    }).join("");
    return `<!doctype html><html lang="en"><head><meta charset="UTF-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-${nonce}'; style-src 'nonce-${nonce}'">
<style nonce="${nonce}">
body { margin: 20px; font: var(--vscode-font-size) var(--vscode-font-family); color: var(--vscode-editor-foreground); }
summary, .columns { display: grid; grid-template-columns: minmax(10em,2fr) minmax(6em,1fr) minmax(6em,1fr) minmax(4em,1fr); gap: 12px; padding: 8px; overflow-wrap: anywhere; }
summary { border-top: 1px solid var(--vscode-panel-border); cursor: pointer; }
summary:hover { background: var(--vscode-list-hoverBackground); }
dt, .columns { color: var(--vscode-descriptionForeground); }
dd { margin: 0 0 8px; overflow-wrap: anywhere; }
dl { padding: 0 8px; }
button { margin: 0 8px 8px; padding: 5px 12px; border: 0; background: var(--vscode-button-background); color: var(--vscode-button-foreground); cursor: pointer; }
</style></head>
<body><h1>${escapeHtml(producer)}</h1>${rows.length ?
        `<div class="columns"><span>File</span><span>Type</span><span>Producing step</span><span>Status</span></div>${contents}` :
        "<h2>No artefacts yet</h2><p>Run this item to produce artefacts.</p>"}
<script nonce="${nonce}">const host = acquireVsCodeApi();
document.addEventListener("click", event => {
    const button = event.target.closest("button[data-row]");
    if (button) host.postMessage({ row: Number(button.dataset.row) });
});</script></body></html>`;
}
