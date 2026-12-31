import * as vscode from "vscode";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import type { ProjectSnapshot, WorkspaceRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";
import { isDeepStrictEqual } from "node:util";

interface SettingsField {
    readonly label: string;
    readonly values: readonly string[];
    readonly source: string;
}

interface SettingsRecord {
    readonly id: string;
    readonly label: string;
    readonly fields: readonly SettingsField[];
}

interface SettingsPage {
    readonly title: string;
    readonly records: readonly SettingsRecord[];
    readonly reason?: string;
}

interface ProjectSettings {
    readonly workspace: WorkspaceRef;
    readonly pages: readonly SettingsPage[];
}

const title = "Sarga Settings";

export class VsCodeSettings {
    private panel?: vscode.WebviewPanel;
    private project?: ProjectSnapshot;
    private settings?: ProjectSettings;
    private failure?: string;
    private page = 0;
    private record?: string;
    private request = 0;
    private scope: "project" | "global" = "project";

    constructor(private readonly views: ReadOnlyViews, private readonly requests: Pick<SargaRequests, "read">) {}

    open(project: ProjectSnapshot | undefined): void {
        if (this.panel) {
            this.select(project);
            this.panel.reveal();
            return;
        }
        this.project = project;
        this.scope = project ? "project" : "global";
        const panel = this.views.presentationPanel(title, this.content(), [], true, action => this.interact(action), recordSelection);
        this.panel = panel;
        panel.onDidDispose(() => {
            this.panel = undefined;
            ++this.request;
            this.settings = undefined;
            this.failure = undefined;
        });
        void this.readCurrentProject();
    }

    select(project: ProjectSnapshot | undefined): void {
        const previous = this.project?.workspace;
        this.project = project;
        if (!isDeepStrictEqual(previous, project?.workspace)) {
            if (previous?.root !== project?.workspace.root) this.record = undefined;
            this.settings = undefined;
            this.failure = undefined;
            void this.readCurrentProject();
        }
        if (this.scope === "project") this.render();
    }

    private interact(action: string): void {
        if (action === "project" || action === "global") {
            this.scope = action;
        } else if (action.startsWith("page:")) {
            const page = Number(action.slice(5));
            if (!Number.isInteger(page) || !this.settings?.pages[page]) return;
            this.page = page;
            this.record = undefined;
        } else if (action.startsWith("record:")) {
            const page = this.settings?.pages[this.page];
            const selected = page?.records[Number(action.slice(7))];
            if (!selected) return;
            this.record = selected.id;
        }
        this.render();
    }

    private async readCurrentProject(): Promise<void> {
        const workspace = this.project?.workspace;
        const request = ++this.request;
        if (!workspace || !this.panel) return;
        try {
            const settings = await this.requests.read<ProjectSettings>("sarga/project/settings", workspace);
            if (this.request !== request || !this.panel) return;
            if (!isDeepStrictEqual(settings.workspace, workspace)) throw new Error("Sarga returned another project revision.");
            this.settings = settings;
        } catch (failure) {
            if (this.request !== request || !this.panel) return;
            this.failure = failure instanceof Error ? failure.message : String(failure);
        }
        if (this.scope === "project") this.render();
    }

    private projectForm(fallback: string): string {
        const page = this.settings?.pages[this.page];
        if (!page) return fallback + (this.failure ? `<p role="status">${escapeHtml(this.failure)}</p>` : "");
        const choices = this.settings?.pages.map((item, index) =>
            `<button data-action="page:${index}" aria-pressed="${index === this.page}">${escapeHtml(item.title)}</button>`).join("") ?? "";
        const selected = page.records.find(record => record.id === this.record) ?? page.records[0];
        const records = page.records.length < 2 ? "" :
            `<label class="setting">Selection<select data-settings-record>
${page.records.map((record, index) => `<option value="${index}"${record === selected ? " selected" : ""}>${escapeHtml(record.label)}</option>`).join("")}
</select></label>`;
        const fields = selected?.fields.map(field => setting(field.label,
            field.values.length ? field.values : ["Unavailable"], field.source)).join("") ??
            "<p>No declarations in this scope.</p>";
        return `<nav class="scope-buttons" aria-label="Project settings pages">${choices}</nav>${records}${fields}
${page.reason ? `<p role="status">${escapeHtml(page.reason)}</p>` : ""}`;
    }

    private render(): void {
        if (this.panel) this.views.updatePresentationPanel(this.panel, title, this.content(), [], true, recordSelection);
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
<section class="settings-fields">${projectScope ? this.projectForm(fields) : fields}</section></main>`;
    }
}

const recordSelection = `document.addEventListener("change", event => {
    if (event.target.matches("[data-settings-record]")) host.postMessage({ action: "record:" + event.target.value });
});`;

function setting(label: string, value: string | readonly string[], source: string): string {
    const values = typeof value === "string" ? [value] : value;
    return `<div class="setting"><strong>${escapeHtml(label)}</strong>
${values.map(item => `<output>${escapeHtml(item)}</output>`).join("")}
<small>${escapeHtml(source)}</small></div>`;
}
