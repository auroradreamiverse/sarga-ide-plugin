import { randomUUID } from "node:crypto";
import { relative, sep } from "node:path";
import * as vscode from "vscode";
import { escapeHtml } from "./ReadOnlyViews";
import type { ModuleFormRequest, ModuleFormUpdate } from "./ScaffoldModuleFormProtocol";
import type { ScaffoldModuleContext, ScaffoldModulePlan, WorkspaceRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";

export class VsCodeScaffoldModuleForm implements vscode.Disposable {
    private readonly forms = new Map<string, { readonly workspace: WorkspaceRef; readonly panel: vscode.WebviewPanel }>();
    private readonly pending = new Map<string, Promise<void>>();
    private disposed = false;

    constructor(private readonly requests: Pick<SargaRequests, "read">, private readonly extension: vscode.Uri,
        private readonly revealModule: (workspace: WorkspaceRef, module: string) => void = () => {}) {}

    async open(workspace: WorkspaceRef, label: string): Promise<void> {
        if (this.disposed) return;
        const existing = this.forms.get(workspace.root);
        if (existing?.workspace.id === workspace.id && existing.workspace.revision === workspace.revision) {
            existing.panel.reveal();
            return;
        }
        const key = JSON.stringify(workspace);
        let opening = this.pending.get(key);
        if (!opening) {
            opening = this.load(workspace, label).finally(() => { this.pending.delete(key); });
            this.pending.set(key, opening);
        }
        await opening;
    }

    private async load(workspace: WorkspaceRef, label: string): Promise<void> {
        const context = await this.requests.read<ScaffoldModuleContext>("sarga/project/moduleChoices", workspace);
        if (this.disposed) return;
        if (context.workspace.root !== workspace.root || context.workspace.id !== workspace.id ||
            context.workspace.revision !== workspace.revision) {
            throw new Error("The selected Sarga project changed. Open New Module again.");
        }
        const previous = this.forms.get(workspace.root);
        if (previous && previous.workspace.id === workspace.id && previous.workspace.revision > workspace.revision) return;
        previous?.panel.dispose();
        const scripts = vscode.Uri.joinPath(this.extension, "out", "src", "webview");
        const panel = vscode.window.createWebviewPanel("sarga.module.create", "New Sarga Module",
            vscode.ViewColumn.Active, { enableScripts: true, localResourceRoots: [scripts], retainContextWhenHidden: true });
        this.forms.set(workspace.root, { workspace, panel });
        this.bindForm(panel, context);
        panel.onDidDispose(() => {
            if (this.forms.get(workspace.root)?.panel === panel) this.forms.delete(workspace.root);
        });
        const script = panel.webview.asWebviewUri(vscode.Uri.joinPath(scripts, "scaffold-module-form.js"));
        panel.webview.html = moduleFormMarkup(context, label, script.toString());
    }

    private bindForm(panel: vscode.WebviewPanel, context: ScaffoldModuleContext): void {
        let pending: vscode.CancellationTokenSource | undefined;
        let reviewed: { request: number; plan: ScaffoldModulePlan } | undefined;
        let creating = false;
        const send = (update: ModuleFormUpdate) => { void panel.webview.postMessage(update); };
        const messages = panel.webview.onDidReceiveMessage(async (event: ModuleFormRequest) => {
            if (creating) return;
            if (event.type === "create") {
                if (reviewed?.request !== event.request) return;
                const { plan } = reviewed;
                reviewed = undefined;
                creating = true;
                try {
                    await this.createApproved(plan);
                    panel.dispose();
                } catch (failure) {
                    send({ type: "problem", request: event.request, message: errorMessage(failure) });
                } finally {
                    creating = false;
                }
                return;
            }
            pending?.cancel();
            reviewed = undefined;
            if (event.type === "cancel") { panel.dispose(); return; }
            if (event.type !== "review") return;
            const source = new vscode.CancellationTokenSource();
            pending = source;
            try {
                const parent = context.parents.find(item => item.id === event.parentId);
                if (!parent || !context.layouts.some(item => item.id === event.layoutId)) {
                    throw new Error("Choose a parent and starter from the selected project.");
                }
                const plan = await this.requests.read<ScaffoldModulePlan>("sarga/project/reviewModule", {
                    workspace: context.workspace, catalogueRevision: context.catalogueRevision, declarationRevision: context.declarationRevision,
                    parent, name: event.name, layoutId: event.layoutId,
                }, source.token);
                if (!source.token.isCancellationRequested) {
                    reviewed = { request: event.request, plan };
                    send({ type: "plan", request: event.request, plan });
                }
            } catch (failure) {
                if (!source.token.isCancellationRequested) {
                    send({ type: "problem", request: event.request, message: errorMessage(failure) });
                }
            } finally {
                if (pending === source) pending = undefined;
                source.dispose();
            }
        });
        panel.onDidDispose(() => { pending?.cancel(); messages.dispose(); });
    }

    private async createApproved(plan: ScaffoldModulePlan): Promise<void> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before creating a Sarga module.");
        const destination = await this.requests.read<string>("sarga/project/createModule", {
            selection: plan.selection, revision: plan.revision,
        });
        if (destination !== plan.destination) throw new Error("Sarga returned a different module destination.");
        this.revealModule(plan.selection.workspace, plan.module.id);
    }

    dispose(): void {
        this.disposed = true;
        for (const { panel } of this.forms.values()) panel.dispose();
    }
}

function errorMessage(failure: unknown): string {
    return failure instanceof Error ? failure.message : String(failure);
}

function moduleFormMarkup(context: ScaffoldModuleContext, label: string, script: string): string {
    const nonce = randomUUID();
    const root = vscode.Uri.parse(context.workspace.root).fsPath;
    const parents = context.parents.map(parent => {
        const directory = relative(root, vscode.Uri.parse(parent.directory).fsPath).split(sep).join("/");
        return `<option value="${escapeHtml(parent.id)}" data-directory="${escapeHtml(directory)}">${escapeHtml(
            parent.id === ":" ? "Project root" : parent.id,
        )}</option>`;
    }).join("");
    const layouts = context.layouts.map(layout => `<option value="${escapeHtml(layout.id)}">${escapeHtml(layout.label)}</option>`).join("");
    const syntax = context.dialect === "JAVA" ? "Java" : "Kotlin";
    return `<!doctype html>
<html lang="en"><head><meta charset="UTF-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-${nonce}'; style-src 'nonce-${nonce}'">
<style nonce="${nonce}">
body { margin: 0; color: var(--vscode-editor-foreground); background: var(--vscode-editor-background);
    font: var(--vscode-font-size) var(--vscode-font-family); }
main { padding: 24px; min-height: calc(100vh - 48px); display: flex; flex-direction: column; box-sizing: border-box; }
h1 { margin: 0 0 12px; font-size: 24px; }
nav { display: flex; gap: 8px; margin-bottom: 16px; border-bottom: 1px solid var(--vscode-panel-border); }
nav button { padding: 8px 6px; border: none; background: transparent; color: var(--vscode-foreground); }
nav button[aria-selected="true"] { border-bottom: 2px solid var(--vscode-focusBorder); }
.field { display: grid; grid-template-columns: minmax(100px, 23%) minmax(0, 1fr);
    gap: 12px; align-items: center; padding: 8px 0; border-bottom: 1px solid var(--vscode-panel-border); min-height: 28px; }
.field > :last-child { box-sizing: border-box; width: min(100%, 560px); overflow-wrap: anywhere; }
select, input { font: inherit; border-radius: 3px; padding: 5px 8px; color: var(--vscode-input-foreground);
    background: var(--vscode-input-background); border: 1px solid var(--vscode-input-border, transparent); }
select { color: var(--vscode-dropdown-foreground); background: var(--vscode-dropdown-background);
    border-color: var(--vscode-dropdown-border, transparent); }
footer { margin-top: auto; display: flex; justify-content: flex-end; gap: 8px; padding: 12px 0 0; }
button { font: inherit; }
footer button { border: 1px solid transparent; border-radius: 4px; padding: 6px 10px;
    color: var(--vscode-button-foreground); background: var(--vscode-button-background); }
#cancel { color: var(--vscode-button-secondaryForeground); background: var(--vscode-button-secondaryBackground); }
#module-error { color: var(--vscode-errorForeground); }
button:disabled { opacity: .55; }
button:focus-visible, input:focus-visible, select:focus-visible { outline: 1px solid var(--vscode-focusBorder); }
nav button:not(:disabled) { cursor: pointer; }
table { width: 100%; margin-top: 16px; border-collapse: collapse; }
td, th { text-align: left; padding: 8px; border: 1px solid var(--vscode-panel-border); overflow-wrap: anywhere; }
th { color: var(--vscode-descriptionForeground); background: var(--vscode-sideBar-background); }
#module-changes td:nth-child(2) { color: var(--vscode-textLink-foreground); }
[hidden] { display: none; }
</style></head>
<body><main>
<h1>New Sarga Module</h1>
<nav role="tablist" aria-label="Module creation"><button type="button" role="tab" id="details-tab" aria-selected="true">Details</button>
<button type="button" role="tab" id="review-tab" aria-selected="false" disabled>Review Files</button></nav>
<section id="module-details" role="tabpanel" aria-labelledby="details-tab">
<div class="field"><span>Project</span><strong id="project-label">${escapeHtml(label)} · ${syntax}</strong></div>
<label class="field"><span>Parent</span><select id="module-parent">${parents}</select></label>
<label class="field"><span>Name</span><input id="module-name" required type="text" autocomplete="off"></label>
<label class="field"><span>Starter</span><select id="module-layout">${layouts}</select></label>
<div class="field"><span>Source syntax</span><span id="module-dialect">${syntax} · inherited from project</span></div>
<div class="field"><span>Gradle Wrapper</span><span>Use the project’s wrapper</span></div>
<div class="field"><span>Destination</span><output id="module-destination" for="module-parent module-name"></output></div>
<p role="alert" id="module-error" hidden></p>
</section>
<section id="module-review" role="tabpanel" aria-labelledby="review-tab" hidden>
<div class="field"><span>Parent</span><span id="review-parent"></span></div>
<div class="field"><span>Starter</span><span id="review-starter"></span></div>
<div class="field"><span>Module name</span><span id="review-name"></span></div>
<div class="field"><span>Source syntax</span><span>${syntax} · inherited from project</span></div>
<div class="field"><span>Gradle path</span><strong id="review-gradle-path"></strong></div>
<div class="field"><span>Gradle Wrapper</span><span>Use the project’s wrapper</span></div>
<table><thead><tr><th>Change</th><th>Path</th></tr></thead><tbody id="module-changes"></tbody></table>
</section>
<footer><button id="cancel" type="button">Cancel</button><button id="review-files" type="button" disabled>Review Files</button>
<button id="review-back" type="button" hidden>Back</button><button id="create-module" type="button" hidden disabled>Create Module</button></footer>
</main><script nonce="${nonce}" src="${escapeHtml(script)}"></script></body></html>`;
}
