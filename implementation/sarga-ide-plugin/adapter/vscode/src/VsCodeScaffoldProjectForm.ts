import { randomUUID } from "node:crypto";
import * as vscode from "vscode";
import { escapeHtml } from "./ReadOnlyViews";
import type { ScaffoldFormEvent, ScaffoldFormUpdate } from "./ScaffoldFormProtocol";
import type { ScaffoldProjectCatalogue, ScaffoldProjectReview } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";

export class VsCodeScaffoldProjectForm implements vscode.Disposable {
    private panel?: vscode.WebviewPanel;
    private disposed = false;

    constructor(private readonly requests: Pick<SargaRequests, "read" | "command">, private readonly extension: vscode.Uri,
        private readonly selectWhenDiscovered: (project: vscode.Uri) => void = () => {}) {}

    bind(): vscode.Disposable {
        return this.requests.command("sarga.newProjectForm", () => this.open());
    }

    private async open(): Promise<void> {
        if (this.disposed || this.reveal()) return;
        const catalogue = await this.requests.read<ScaffoldProjectCatalogue>("sarga/project/types", undefined);
        if (this.disposed || this.reveal()) return;
        const assets = vscode.Uri.joinPath(this.extension, "out", "src", "webview");
        const panel = vscode.window.createWebviewPanel("sarga.project.create", "New Sarga Project",
            vscode.ViewColumn.Active, { enableScripts: true, localResourceRoots: [assets], retainContextWhenHidden: true });
        this.panel = panel;
        this.bindForm(panel, catalogue, assets);
    }

    private bindForm(panel: vscode.WebviewPanel, catalogue: ScaffoldProjectCatalogue, assets: vscode.Uri): void {
        let location = vscode.workspace.workspaceFolders?.find(folder => folder.uri.scheme === "file")?.uri;
        let pending: vscode.CancellationTokenSource | undefined;
        let reviewed: { request: number; plan: ScaffoldProjectReview } | undefined;
        let creating = false;
        const send = (update: ScaffoldFormUpdate) => { void panel.webview.postMessage(update); };
        const binding = panel.webview.onDidReceiveMessage(async (event: ScaffoldFormEvent) => {
            if (creating) return;
            if (event.type === "create") {
                if (reviewed?.request !== event.request) return;
                const { plan } = reviewed;
                reviewed = undefined;
                creating = true;
                try {
                    const destination = await this.createApproved(plan);
                    send({ type: "created", request: event.request, path: destination.fsPath });
                    await this.showCreatedProject(destination);
                } catch (failure) {
                    send({ type: "failure", request: event.request, message: failure instanceof Error ? failure.message : String(failure) });
                } finally {
                    creating = false;
                }
            } else if (event.type === "chooseLocation") {
                const [selected] = await vscode.window.showOpenDialog({
                    defaultUri: location, canSelectFiles: false, canSelectFolders: true, openLabel: "Select Folder",
                }) ?? [];
                if (selected?.scheme !== "file" || selected.toString() === location?.toString()) return;
                location = selected;
                reviewed = undefined;
                pending?.cancel();
                send({ type: "location", path: selected.fsPath });
            } else if (event.type === "invalidate") {
                pending?.cancel();
                reviewed = undefined;
            } else if (event.type === "review") {
                pending?.cancel();
                reviewed = undefined;
                const review = new vscode.CancellationTokenSource();
                pending = review;
                try {
                    if (!location) throw new Error("Choose a local parent folder.");
                    const selection = { ...event.selection, location: location.toString() };
                    const plan = await this.requests.read<ScaffoldProjectReview>("sarga/project/reviewNew", selection, review.token);
                    if (pending === review && !review.token.isCancellationRequested) {
                        reviewed = { request: event.request, plan };
                        send({ type: "review", request: event.request, path: vscode.Uri.parse(plan.destination).fsPath, plan });
                    }
                } catch (failure) {
                    if (pending === review && !review.token.isCancellationRequested) {
                        send({ type: "failure", request: event.request, message: failure instanceof Error ? failure.message : String(failure) });
                    }
                } finally {
                    if (pending === review) pending = undefined;
                    review.dispose();
                }
            }
        });
        panel.onDidDispose(() => {
            pending?.cancel();
            binding.dispose();
            if (this.panel === panel) this.panel = undefined;
        });
        const script = panel.webview.asWebviewUri(vscode.Uri.joinPath(assets, "scaffold-project-form.js"));
        panel.webview.html = scaffoldProjectMarkup(catalogue, location?.fsPath ?? "", script.toString());
    }

    private async createApproved(plan: ScaffoldProjectReview): Promise<vscode.Uri> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before creating a Sarga project.");
        const destination = await this.requests.read<string>("sarga/project/createNew", { selection: plan.selection, revision: plan.revision });
        if (destination !== plan.destination) throw new Error("Sarga returned a different project destination.");
        return vscode.Uri.parse(destination);
    }

    private async showCreatedProject(destination: vscode.Uri): Promise<void> {
        if (vscode.workspace.getWorkspaceFolder(destination)) {
            this.selectWhenDiscovered(destination);
        } else if (await vscode.window.showInformationMessage(`Created ${destination.fsPath}.`, "Open Project") === "Open Project") {
            await vscode.commands.executeCommand("vscode.openFolder", destination, { forceNewWindow: true });
        }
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

function scaffoldProjectMarkup(catalogue: ScaffoldProjectCatalogue, location: string, script: string): string {
    const nonce = randomUUID();
    const data = escapeHtml(JSON.stringify(catalogue));
    return `<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-${nonce}'; style-src 'nonce-${nonce}'">
<style nonce="${nonce}">
body { color: var(--vscode-editor-foreground); background: var(--vscode-editor-background);
    font: var(--vscode-font-size) var(--vscode-font-family); margin: 0; }
main { margin: 24px auto; padding: 0 24px; max-width: 1150px; }
h1 { margin: 0 0 20px; font-size: 24px; }
nav { display: flex; border-bottom: 1px solid var(--vscode-panel-border); margin-bottom: 14px; }
nav button { background: transparent; color: var(--vscode-foreground); border: 0; padding: 9px 10px; }
nav button[aria-selected="true"] { border-bottom: 2px solid var(--vscode-focusBorder); }
.fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 12px; }
#folders { margin-top: 12px; }
label { display: block; min-width: 0; }
label span { display: block; margin-bottom: 6px; color: var(--vscode-descriptionForeground); }
select, input { box-sizing: border-box; width: 100%; padding: 6px 8px; font: inherit;
    color: var(--vscode-input-foreground); background: var(--vscode-input-background);
    border: 1px solid var(--vscode-input-border, transparent); border-radius: 3px; }
select { color: var(--vscode-dropdown-foreground); background: var(--vscode-dropdown-background);
    border-color: var(--vscode-dropdown-border, transparent); }
input:focus, select:focus, button:focus-visible { outline: 1px solid var(--vscode-focusBorder); }
button { font: inherit; padding: 6px 10px; border-radius: 4px; cursor: pointer; border: 1px solid transparent;
    color: var(--vscode-button-foreground); background: var(--vscode-button-background); }
button:disabled { opacity: .6; cursor: default; }
.secondary { color: var(--vscode-button-secondaryForeground); background: var(--vscode-button-secondaryBackground); }
.location { display: flex; gap: 6px; }
.actions { margin-top: 14px; display: flex; gap: 8px; }
#problem { color: var(--vscode-errorForeground); }
table { width: 100%; border-collapse: collapse; margin: 14px 0; }
td, th { text-align: left; padding: 8px 10px; overflow-wrap: anywhere; border: 1px solid var(--vscode-panel-border); }
th { color: var(--vscode-descriptionForeground); background: var(--vscode-sideBar-background); }
dt { color: var(--vscode-descriptionForeground); }
dd { margin: 0 0 8px; overflow-wrap: anywhere; }
[hidden] { display: none; }
</style></head>
<body><main data-catalogue="${data}" data-location="${escapeHtml(location)}">
<h1>New Sarga Project</h1>
<nav role="tablist" aria-label="Project creation"><button id="details-tab" type="button" role="tab" aria-selected="true">Details</button>
<button id="review-tab" type="button" role="tab" aria-selected="false" disabled>Review Files</button></nav>
<form id="details" aria-labelledby="details-tab">
<div class="fields">
<label><span>Project type</span><select id="type"></select></label>
<label id="layout-field"><span>Layout</span><select id="layout"></select></label>
<label><span>Name</span><input id="name" required></label>
<label><span>Syntax</span><select id="syntax"></select></label>
<label><span>Location</span><div class="location"><input id="location" readonly>
<button class="secondary" id="browse" type="button">Browse</button></div></label>
<label id="profile-field"><span>Profile</span><select id="profile"></select></label>
</div>
<div class="fields" id="folders"></div>
<p role="alert" id="problem" hidden></p>
<div class="actions"><button id="review" type="submit">Review Files</button></div>
</form>
<section role="tabpanel" id="review-panel" aria-labelledby="review-tab" hidden>
<dl><dt>Destination</dt><dd id="destination"></dd><dt>Syntax</dt><dd id="review-syntax"></dd></dl>
<table><thead><tr><th>Change</th><th>Path or declaration</th></tr></thead><tbody id="changes"></tbody></table>
<p role="status" id="created-status" hidden></p>
<div class="actions"><button type="button" class="secondary" id="back">Back</button>
<button type="button" id="create" disabled>Create Project</button></div>
</section>
</main><script nonce="${nonce}" src="${escapeHtml(script)}"></script></body></html>`;
}
