import * as vscode from "vscode";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import type { ProjectSnapshot } from "./SargaProtocol";

const title = "Sarga Settings";

export class VsCodeSettings {
    private panel?: vscode.WebviewPanel;
    private project?: ProjectSnapshot;
    private scope: "project" | "global" = "project";

    constructor(private readonly views: ReadOnlyViews) {}

    open(project: ProjectSnapshot | undefined): void {
        this.project = project;
        if (this.panel) {
            this.panel.reveal();
            this.render();
            return;
        }
        this.scope = project ? "project" : "global";
        const panel = this.views.presentationPanel(title, this.content(), [], true, action => {
            if (action !== "project" && action !== "global") return;
            this.scope = action;
            this.render();
        });
        this.panel = panel;
        panel.onDidDispose(() => { this.panel = undefined; });
    }

    select(project: ProjectSnapshot | undefined): void {
        this.project = project;
        if (this.scope === "project") this.render();
    }

    private render(): void {
        if (this.panel) this.views.updatePresentationPanel(this.panel, title, this.content(), [], true);
    }

    private content(): string {
        const project = this.project;
        const projectScope = this.scope === "project";
        const javaHome = vscode.workspace.getConfiguration("sarga").inspect<string>("javaHome")?.globalValue?.trim();
        const fields = projectScope ? project ? [
            setting("Source syntax", project.dialect === "JAVA" ? "Java" : "Kotlin", "Project declaration"),
            setting("Active SDK", project.active?.sdk ?? "Default SDK", project.active ? "Project target" : "Sarga default"),
        ].join("") : "<p>Open a Sarga project to see its settings.</p>" : [
            setting("Java home", javaHome || "Auto-detected", javaHome ? "User setting" : "Editor default"),
            setting("Editor runtime", `Node.js ${process.versions.node}`, "VS Code extension host"),
        ].join("");
        const button = (scope: "project" | "global", label: string) =>
            `<button data-action="${scope}" aria-pressed="${this.scope === scope}">${label}</button>`;
        return `<style>
.scope-buttons { display: flex; gap: .5rem; }
.scope-buttons button[aria-pressed=true] { border-color: var(--vscode-focusBorder); }
.settings-fields { display: grid; gap: .85rem; max-width: 46rem; }
.setting { display: grid; gap: .25rem; }
.setting output { overflow-wrap: anywhere; }
.setting small { color: var(--vscode-descriptionForeground); }
</style><main><h1>${title}</h1>
<nav class="scope-buttons" aria-label="Settings scope">${button("project", "Project")}${button("global", "Global Defaults")}</nav>
<h2>${projectScope ? escapeHtml(project?.workspace.id ?? "Project") : "Global Defaults"}</h2>
<section class="settings-fields">${fields}</section></main>`;
    }
}

function setting(label: string, value: string, source: string): string {
    return `<label class="setting">${label}<output>${escapeHtml(value)}</output><small>${source}</small></label>`;
}
