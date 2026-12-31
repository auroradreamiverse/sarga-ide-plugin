import { randomUUID } from "node:crypto";
import { posix } from "node:path";
import * as vscode from "vscode";
import { escapeHtml } from "./ReadOnlyViews";
import type { BuildResultAction, BuildResultActions } from "./VsCodeRunProgress";
import type { ArtefactRef, ArtefactSummary } from "./SargaProtocol";

export function showSavedArtefacts(
    producer: string, rows: readonly ArtefactSummary[], open: (ref: ArtefactRef) => Promise<void>,
    resolve?: BuildResultActions,
): void {
    const panel = vscode.window.createWebviewPanel("sarga.savedArtefacts", "View Artefacts", vscode.ViewColumn.Active, {
        enableScripts: true, localResourceRoots: [],
    });
    const actions = new Map<number, readonly BuildResultAction[]>();
    const receive = panel.webview.onDidReceiveMessage(async (message: { row?: unknown; command?: unknown }) => {
        if (typeof message?.row !== "number" || !Number.isInteger(message.row)) return;
        const id = message.row;
        const row = rows[id];
        if (!row?.ref.receiptId || row.metadata.availability !== "current") return;
        try {
            if (message.command === "show") {
                const offered = await resolve?.(row.ref);
                actions.set(id, offered ?? []);
                await panel.webview.postMessage({ row: id, actions: offered ?? [] });
            } else if (message.command === "open") {
                await open(row.ref);
            } else {
                const choice = actions.get(id)?.find(action => action.id === message.command && !action.problem);
                if (choice) await resolve?.(row.ref, choice.id);
            }
        } catch (error) {
            void vscode.window.showErrorMessage(error instanceof Error ? error.message : String(error));
        }
    });
    panel.onDidDispose(() => receive.dispose());
    panel.webview.html = savedArtefactMarkup(producer, rows, !!resolve);
}

function savedArtefactMarkup(producer: string, rows: readonly ArtefactSummary[], actions: boolean): string {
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
        const command = actions ? "show" : "open";
        const open = state === "current" && ref.receiptId
            ? `<button data-row="${index}" data-command="${command}">${actions ? "Actions" : "Open"}</button>`
            : "";
        const available = state === "current" ? ` data-available-row="${index}"` : "";
        return `<details${available}${index === 0 ? " open" : ""}><summary><span>${name}</span><span>${escapeHtml(ref.format)}</span>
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
menu { position: fixed; margin: 0; padding: 4px; background: var(--vscode-menu-background); color: var(--vscode-menu-foreground); border: 1px solid var(--vscode-menu-border); box-shadow: 0 2px 6px var(--vscode-widget-shadow); }
menu button { display: block; width: 100%; margin: 0; padding: 5px 16px; text-align: left; background: transparent; color: inherit; }
menu button:hover, menu button:focus-visible { background: var(--vscode-menu-selectionBackground); color: var(--vscode-menu-selectionForeground); }
menu button:disabled { color: var(--vscode-disabledForeground); cursor: default; }
</style></head>
<body><h1>${escapeHtml(producer)}</h1>${rows.length ?
        `<div class="columns"><span>File</span><span>Type</span><span>Producing step</span><span>Status</span></div>${contents}` :
        "<h2>No artefacts yet</h2><p>Run this item to produce artefacts.</p>"}
<menu hidden aria-label="Artefact actions"></menu>
<script nonce="${nonce}">const host = acquireVsCodeApi();
const menu = document.querySelector("menu");
let chosen;
function show(row, x, y) {
    chosen = row;
    menu.hidden = true;
    menu.style.left = x + "px";
    menu.style.top = y + "px";
    host.postMessage({ row, command: "show" });
}
window.addEventListener("message", event => {
    const {row, actions} = event.data;
    if (row !== chosen || !actions.length) return;
    menu.replaceChildren(...actions.map(action => {
        const button = document.createElement("button");
        button.dataset.row = row;
        button.dataset.command = action.id;
        button.textContent = action.title;
        button.disabled = !!action.problem;
        if (action.problem) button.title = action.problem;
        return button;
    }));
    menu.hidden = false;
    const rect = menu.getBoundingClientRect();
    menu.style.left = Math.max(0, Math.min(rect.left, innerWidth - rect.width)) + "px";
    menu.style.top = Math.max(0, Math.min(rect.top, innerHeight - rect.height)) + "px";
    menu.querySelector("button:not(:disabled)")?.focus();
});
document.addEventListener("contextmenu", event => {
    const details = event.target.closest("[data-available-row]");
    if (!${actions} || !details) return;
    event.preventDefault();
    show(Number(details.dataset.availableRow), event.clientX, event.clientY);
});
document.addEventListener("keydown", event => {
    if (event.key === "Escape") { chosen = undefined; menu.hidden = true; }
});
document.addEventListener("click", event => {
    const button = event.target.closest("button[data-row]");
    if (button?.dataset.command === "show") {
        const rect = button.getBoundingClientRect();
        show(Number(button.dataset.row), rect.left, rect.bottom);
        return;
    }
    chosen = undefined;
    menu.hidden = true;
    if (button) host.postMessage({ row: Number(button.dataset.row), command: button.dataset.command });
});</script></body></html>`;
}
