import { randomUUID } from "node:crypto";
import * as vscode from "vscode";
import type { BuildMeasurementBinding, BuildMeasurementSet } from "./BuildMeasurementProtocol";
import { escapeHtml } from "./ReadOnlyViews";

export class VsCodeMeasurementView implements vscode.Disposable {
    private panel?: vscode.WebviewPanel;
    private generation = 0;

    show(
        owner: string,
        set: BuildMeasurementSet,
        select: (binding: BuildMeasurementBinding) => void,
        previouslySelected?: string,
    ): void {
        const generation = ++this.generation;
        this.panel?.dispose();
        const title = set.title;
        const panel = vscode.window.createWebviewPanel("sarga.measurements", title, vscode.ViewColumn.Active,
            { enableScripts: true, localResourceRoots: [] });
        this.panel = panel;
        const variant = Math.max(0, set.variants.findIndex(item => item.binding.variant === previouslySelected));
        const first = set.variants[variant];
        if (first) select(first.binding);
        const listener = panel.webview.onDidReceiveMessage((change: { variant?: number }) => {
            if (generation !== this.generation || !Number.isInteger(change.variant)) return;
            const selected = set.variants[change.variant!];
            if (selected) select(selected.binding);
        });
        panel.onDidDispose(() => {
            listener.dispose();
            if (this.panel === panel) this.panel = undefined;
        });
        panel.webview.html = measurementMarkup(owner, set, variant);
    }

    dispose(): void { this.panel?.dispose(); }
}

function measurementMarkup(owner: string, set: BuildMeasurementSet, variant: number): string {
    const nonce = randomUUID();
    const options = set.variants.map((item, index) => `<option value="${index}"${index === variant ? " selected" : ""}>${escapeHtml(item.label)}</option>`);
    const data = JSON.stringify(set.variants.map(item => item.sections)).replace(/</gu, "\\u003c");
    return `<!doctype html>
<html lang="en"><head><meta charset="UTF-8"><meta http-equiv="Content-Security-Policy"
content="default-src 'none'; script-src 'nonce-${nonce}'; style-src 'nonce-${nonce}'"><style nonce="${nonce}">
body { margin: 20px; color: var(--vscode-editor-foreground); background: var(--vscode-editor-background); font: var(--vscode-font-size) var(--vscode-font-family); }
h1 { margin: 8px 0 16px; }
h2 { font-size: 15px; }
label { display: flex; align-items: center; gap: 12px; }
select { padding: 5px 8px; background: var(--vscode-dropdown-background); color: var(--vscode-dropdown-foreground); border: 1px solid var(--vscode-dropdown-border); border-radius: 3px; }
main { display: grid; grid-template-columns: minmax(110px, 24%) minmax(0, 1fr); margin-top: 16px; border: 1px solid var(--vscode-panel-border); border-radius: 5px; }
nav { display: flex; flex-direction: column; padding: 8px; background: var(--vscode-sideBar-background); }
nav button { text-align: left; }
nav button[aria-current="true"] { background: var(--vscode-list-activeSelectionBackground); color: var(--vscode-list-activeSelectionForeground); }
article { padding: 0 14px 14px; }
table { width: 100%; text-align: left; border-collapse: collapse; }
th, td { width: 50%; padding: 8px 6px; border-bottom: 1px solid var(--vscode-panel-border); }
th { color: var(--vscode-descriptionForeground); font-weight: normal; }
footer { display: flex; justify-content: flex-end; align-items: center; gap: 10px; padding-top: 12px; }
button { font: inherit; padding: 5px 7px; color: inherit; background: transparent; border: 0; border-radius: 3px; cursor: pointer; }
footer button { border: 1px solid var(--vscode-panel-border); }
button:focus-visible { outline: 1px solid var(--vscode-focusBorder); }
button:disabled { opacity: .6; cursor: default; }
</style></head>
<body><p>${escapeHtml(owner)}</p><h1>${escapeHtml(set.title)}</h1>
<label>Variant <select id="variant">${options.join("")}</select></label>
<main><nav id="sections" aria-label="Measurement sections"></nav><article>
<h2 id="heading"></h2><table><tbody id="values"></tbody></table>
<footer><button id="previous" type="button">Previous</button><span id="position" aria-live="polite"></span><button id="next" type="button">Next</button></footer>
</article></main>
<script nonce="${nonce}">
const host = acquireVsCodeApi();
const groups = ${data};
const variant = document.querySelector("#variant");
const sections = document.querySelector("#sections");
const heading = document.querySelector("#heading");
const values = document.querySelector("#values");
const previous = document.querySelector("#previous");
const next = document.querySelector("#next");
const position = document.querySelector("#position");
let page = 0;
const selected = () => groups[Number(variant.value)] ?? [];
function show(index) {
    const pages = selected();
    page = Math.max(0, Math.min(index, pages.length - 1));
    const section = pages[page];
    heading.textContent = section?.title ?? "No measurement values";
    position.textContent = pages.length ? (page + 1) + " of " + pages.length : "";
    previous.disabled = page === 0;
    next.disabled = page + 1 >= pages.length;
    values.replaceChildren(...(section?.values ?? []).map(parameter => {
        const row = document.createElement("tr");
        const name = document.createElement("th");
        const value = document.createElement("td");
        name.scope = "row";
        name.textContent = parameter.name;
        value.textContent = [parameter.value, parameter.unit].filter(Boolean).join(" ");
        row.append(name, value);
        return row;
    }));
    for (const [index, button] of Array.from(sections.children).entries()) button.setAttribute("aria-current", String(index === page));
}
function load() {
    sections.replaceChildren(...selected().map((section, index) => {
        const link = document.createElement("button");
        link.type = "button";
        link.textContent = section.title;
        link.addEventListener("click", () => show(index));
        return link;
    }));
    show(0);
}
variant.addEventListener("change", () => {
    host.postMessage({ variant: Number(variant.value) });
    load();
});
previous.addEventListener("click", () => show(page - 1));
next.addEventListener("click", () => show(page + 1));
load();
</script></body></html>`;
}
