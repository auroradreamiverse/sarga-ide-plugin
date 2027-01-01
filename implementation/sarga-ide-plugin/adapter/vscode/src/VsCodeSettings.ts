import { constants } from "node:fs";
import { access, readFile } from "node:fs/promises";
import { isAbsolute, join } from "node:path";
import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import type { ProjectSnapshot, WorkspaceRef } from "./SargaProtocol";
import { VsCodeToolSettings, toolSettingsScript, type ToolVersions } from "./VsCodeToolSettings";
import type { SargaRequests } from "./SargaRequests";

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
    readonly toolVersions?: ToolVersions;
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
    private javaHome = "";
    private javaDraft = "";
    private javaProblem = "";
    private saved = "";
    private applying = false;
    private scope: "project" | "global" = "project";

    private readonly tools: VsCodeToolSettings;

    constructor(private readonly views: ReadOnlyViews, private readonly requests: Pick<SargaRequests, "read">) {
        this.tools = new VsCodeToolSettings(requests, views, () => {
            const workspace = this.project?.workspace;
            const tools = this.settings?.toolVersions;
            return workspace && tools && this.panel && this.scope === "project" &&
                this.settings?.pages[this.page]?.title === "Tools" ? { workspace, tools } : undefined;
        }, () => void this.readCurrentProject(), () => this.render());
    }

    open(project: ProjectSnapshot | undefined): void {
        if (this.panel) {
            this.select(project);
            this.panel.reveal();
            return;
        }
        this.project = project;
        this.tools.reset();
        this.javaHome = this.currentJavaHome();
        this.javaDraft = this.javaHome;
        this.javaProblem = "";
        this.saved = "";
        this.scope = project ? "project" : "global";
        const panel = this.views.presentationPanel(title, this.content(), [], true, action => this.interact(action), recordSelection + toolSettingsScript);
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
            if (previous?.root !== project?.workspace.root) {
                this.record = undefined;
                this.tools.reset();
            }
            this.settings = undefined;
            this.failure = undefined;
            void this.readCurrentProject();
        } else if (this.settings?.pages[this.page]?.title === "Tools") {
            void this.readCurrentProject();
        }
        if (this.scope === "project") this.render();
    }

    private interact(action: string): void {
        if (action.startsWith("tools-")) {
            void this.tools.interact(action);
            return;
        }
        if (action === "apply-java") {
            void this.applyJavaHome();
            return;
        }
        if (action.startsWith("java-draft:")) {
            this.javaDraft = action.slice("java-draft:".length);
            return;
        }
        if (action === "browse-java") {
            void this.browseJavaHome();
            return;
        }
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

    private currentJavaHome(): string {
        return vscode.workspace.getConfiguration("sarga").inspect<string>("javaHome")?.globalValue?.trim() ?? "";
    }

    private async browseJavaHome(): Promise<void> {
        const panel = this.panel;
        if (this.scope !== "global" || !vscode.workspace.isTrusted) return;
        const chosen = await vscode.window.showOpenDialog({
            canSelectFiles: false, canSelectFolders: true, canSelectMany: false, openLabel: "Select JDK",
        });
        if (!panel || this.panel !== panel || !chosen?.[0]) return;
        this.javaDraft = chosen[0].fsPath;
        this.javaProblem = "";
        this.render();
    }

    private async applyJavaHome(): Promise<void> {
        if (this.scope !== "global" || !vscode.workspace.isTrusted || this.applying) return;
        const panel = this.panel;
        const draft = this.javaDraft.trim();
        this.applying = true;
        this.javaProblem = "";
        this.saved = "";
        this.render();
        try {
            await validateJavaHome(draft);
            if (!panel || this.panel !== panel) return;
            if (this.currentJavaHome() !== this.javaHome) {
                this.javaHome = this.currentJavaHome();
                throw new Error("Java home changed elsewhere. Review its current value before applying again.");
            }
            const configuration = vscode.workspace.getConfiguration("sarga");
            await configuration.update("javaHome", draft || undefined, vscode.ConfigurationTarget.Global);
            this.javaHome = this.currentJavaHome();
            if (this.javaHome !== draft) throw new Error("VS Code did not confirm the requested Java home.");
            this.javaDraft = this.javaHome;
            this.saved = "Saved for Global Defaults. Reload Window to apply it to the language server.";
        } catch (failure) {
            this.javaProblem = failure instanceof Error ? failure.message : String(failure);
        } finally {
            this.applying = false;
            if (this.panel === panel) this.render();
        }
    }

    private globalForm(): string {
        const trusted = vscode.workspace.isTrusted;
        const locked = !trusted || this.applying ? " disabled" : "";
        return `<form id="java-settings" class="setting">
<label for="java-home">Java home</label>
<div class="scope-buttons"><input id="java-home" type="text" value="${escapeHtml(this.javaDraft)}"
placeholder="Auto-detected" aria-describedby="java-home-status"${locked}>
<button type="button" data-action="browse-java"${locked}>Browse</button></div>
<small>Effective value · ${escapeHtml(this.javaHome || "Auto-detected")} · ${this.javaHome ? "User setting" : "Editor default"}</small>
<p id="java-home-status" role="status">${escapeHtml(this.javaProblem || this.saved || (!trusted ? "Trust the workspace to edit the editor runtime." : ""))}</p>
<div><button type="submit"${locked}>Apply</button></div></form>
${setting("Editor runtime", `Node.js ${process.versions.node}`, "VS Code extension host")}
<p>Shared SDK, tool and Gradle defaults are read-only with this Sarga SDK.</p>`;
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
        if (page.title === "Tools" && this.settings?.toolVersions) {
            return `<nav class="scope-buttons" aria-label="Project settings pages">${choices}</nav>${this.tools.render(this.settings.toolVersions)}`;
        }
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
        if (this.panel) this.views.updatePresentationPanel(this.panel, title, this.content(), [], true, recordSelection + toolSettingsScript);
    }

    private content(): string {
        const project = this.project;
        const projectScope = this.scope === "project";
        const fields = projectScope ? project ? [
            setting("Source syntax", project.dialect === "JAVA" ? "Java" : "Kotlin", "Project declaration"),
            setting("Active SDK", project.active?.sdk ?? "Default SDK", project.active ? "Project target" : "Sarga default"),
        ].join("") : "<p>Open a Sarga project to see its settings.</p>" : this.globalForm();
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
<section class="settings-fields">${projectScope ? this.projectForm(fields) : fields}</section>
${projectScope && project && this.settings?.pages[this.page]?.title !== "Tools" ? '<p>Project settings are read-only with this Sarga SDK.</p>' : ""}</main>`;
    }
}

const recordSelection = `document.addEventListener("change", event => {
    if (event.target.matches("[data-settings-record]")) host.postMessage({ action: "record:" + event.target.value });
});
document.addEventListener("input", event => {
    if (event.target.id === "java-home") host.postMessage({ action: "java-draft:" + event.target.value });
});
document.addEventListener("submit", event => {
    if (event.target.id !== "java-settings") return;
    event.preventDefault();
    host.postMessage({ action: "java-draft:" + document.getElementById("java-home").value });
    host.postMessage({ action: "apply-java" });
});`;

async function validateJavaHome(home: string): Promise<void> {
    if (!home) return;
    if (!isAbsolute(home)) throw new Error("Enter an absolute JDK home path.");
    const executable = join(home, "bin", process.platform === "win32" ? "java.exe" : "java");
    let release: string;
    try {
        await access(executable, constants.X_OK);
        release = await readFile(join(home, "release"), "utf8");
    } catch {
        throw new Error("Select an installed JDK with a Java launcher and release metadata.");
    }
    const version = /^JAVA_VERSION="(\d+)/mu.exec(release);
    if (!version || Number(version[1]) < 21) throw new Error("Select JDK 21 or later.");
}

function setting(label: string, value: string | readonly string[], source: string): string {
    const values = typeof value === "string" ? [value] : value;
    return `<div class="setting"><strong>${escapeHtml(label)}</strong>
${values.map(item => `<output>${escapeHtml(item)}</output>`).join("")}
<small>${escapeHtml(source)}</small></div>`;
}
