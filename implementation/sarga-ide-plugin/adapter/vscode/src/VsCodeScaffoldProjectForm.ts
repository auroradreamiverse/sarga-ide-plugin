import { randomUUID } from "node:crypto";
import * as vscode from "vscode";
import { escapeHtml } from "./ReadOnlyViews";
import type { ScaffoldProjectCatalogue } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";

export class VsCodeScaffoldProjectForm implements vscode.Disposable {
    private panel?: vscode.WebviewPanel;
    private disposed = false;

    constructor(private readonly requests: Pick<SargaRequests, "read" | "command">) {}

    bind(): vscode.Disposable {
        return this.requests.command("sarga.newProjectForm", () => this.open());
    }

    private async open(): Promise<void> {
        if (this.disposed || this.reveal()) return;
        const catalogue = await this.requests.read<ScaffoldProjectCatalogue>("sarga/project/types", undefined);
        if (this.disposed || this.reveal()) return;
        const panel = vscode.window.createWebviewPanel("sarga.project.create", "New Sarga Project",
            vscode.ViewColumn.Active, { enableScripts: true, localResourceRoots: [] });
        this.panel = panel;
        panel.onDidDispose(() => { if (this.panel === panel) this.panel = undefined; });
        panel.webview.html = scaffoldProjectMarkup(catalogue);
    }

    private reveal(): boolean {
        this.panel?.reveal();
        return !!this.panel;
    }

    dispose(): void {
        this.disposed = true;
        this.panel?.dispose();
    }
}

function scaffoldProjectMarkup(catalogue: ScaffoldProjectCatalogue): string {
    const nonce = randomUUID();
    const data = escapeHtml(JSON.stringify(catalogue));
    return `<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-${nonce}'; style-src 'nonce-${nonce}'">
<style nonce="${nonce}">
body { color: var(--vscode-editor-foreground); background: var(--vscode-editor-background);
    font: var(--vscode-font-size) var(--vscode-font-family); margin: 0; }
main { max-width: 720px; margin: 32px auto; padding: 0 24px; }
h1 { margin: 0 0 22px; font-size: 24px; }
label { display: block; margin: 16px 0; }
label span { display: block; margin-bottom: 6px; }
select { width: 100%; padding: 6px 8px; font: inherit; color: var(--vscode-dropdown-foreground);
    background-color: var(--vscode-dropdown-background); border: 1px solid var(--vscode-dropdown-border, transparent);
    border-radius: 3px; }
select:focus { outline: 1px solid var(--vscode-focusBorder); outline-offset: -1px; }
[hidden] { display: none; }
</style></head>
<body><main data-catalogue="${data}">
<h1>New Sarga Project</h1>
<label><span>Project type</span><select id="type"></select></label>
<label id="layout-field"><span>Layout</span><select id="layout"></select></label>
</main>
<script nonce="${nonce}">
const catalogue = JSON.parse(document.querySelector("main").dataset.catalogue);
const type = document.querySelector("#type");
const layout = document.querySelector("#layout");
const options = rows => rows.map(row => new Option(row.label, row.id));
type.replaceChildren(...options(catalogue.projectTypes));
const update = () => {
    const selected = catalogue.projectTypes.find(project => project.id === type.value);
    const layouts = selected?.layouts ?? [];
    layout.replaceChildren(...options(layouts));
    document.querySelector("#layout-field").hidden = layouts.length <= 1;
};
type.addEventListener("change", update);
update();
</script></body></html>`;
}
