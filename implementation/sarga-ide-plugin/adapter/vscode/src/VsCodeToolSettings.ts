import { createHash } from "node:crypto";
import { realpath } from "node:fs/promises";
import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import { escapeHtml, type ReadOnlyViews } from "./ReadOnlyViews";
import type { WorkspaceRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";

export interface ToolVersion {
    readonly toolId: string;
    readonly minVersion: string;
    readonly maxVersion: string;
    readonly executablePath?: string;
    readonly installationPath?: string;
}

export interface ToolVersions {
    readonly owner: "authored" | "gradle" | "missing" | "invalid";
    readonly source?: string;
    readonly revision?: string;
    readonly tools: readonly ToolVersion[];
    readonly reason?: string;
}

interface VersionEdit {
    readonly workspace: WorkspaceRef;
    readonly source: string;
    readonly revision: string;
    readonly start: number;
    readonly end: number;
    readonly replacement: string;
    readonly before?: ToolVersion;
    readonly after: ToolVersion;
}

export class VsCodeToolSettings {
    private selected?: string;
    private draft?: ToolVersion;
    private status = "";
    private busy = false;

    constructor(private readonly requests: Pick<SargaRequests, "read">,
        private readonly views: Pick<ReadOnlyViews, "openSource">,
        private readonly current: () => { workspace: WorkspaceRef; tools: ToolVersions } | undefined,
        private readonly refresh: () => void, private readonly repaint: () => void) {}

    reset(): void {
        this.selected = undefined;
        this.draft = undefined;
        this.status = "";
    }

    async interact(action: string): Promise<void> {
        const scope = this.current();
        if (!scope || this.busy) return;
        try {
            if (action === "tools-source" && scope.tools.source) {
                await this.views.openSource(scope.tools.source, undefined, true);
            } else if (action.startsWith("tools-select:")) {
                const index = Number(action.slice("tools-select:".length));
                this.selected = scope.tools.tools[index]?.toolId ?? "";
                this.draft = undefined;
                this.status = "";
            } else if (action.startsWith("tools-review:") && scope.tools.owner === "authored") {
                const fields: unknown = JSON.parse(action.slice("tools-review:".length));
                this.draft = readDraft(fields);
                await this.review(scope.workspace, scope.tools, this.draft);
            }
        } catch (failure) {
            if (this.current()?.workspace.root === scope.workspace.root) {
                this.status = failure instanceof Error ? failure.message : String(failure);
                this.refresh();
            }
        } finally {
            this.repaint();
        }
    }

    private async review(workspace: WorkspaceRef, tools: ToolVersions, tool: ToolVersion): Promise<void> {
        if (!vscode.workspace.isTrusted || !tools.revision || !tools.source) return;
        this.busy = true;
        this.status = "";
        try {
            const input = { workspace, revision: tools.revision, tool };
            const query = () => this.requests.read<VersionEdit>("sarga/project/previewToolVersion", input);
            const review = await query();
            this.check(review, workspace, tools);
            const choice = await vscode.window.showWarningMessage("Apply Sarga tool settings?", {
                modal: true, detail: [review.source, describe(review.before), describe(review.after)].join("\n\n"),
            }, "Apply");
            if (choice !== "Apply") return;
            const current = await query();
            this.check(current, workspace, tools);
            if (!isDeepStrictEqual(review, current)) throw new Error("The tool declaration changed. Review it again.");
            await this.apply(review, workspace, tools);
            this.selected = tool.toolId;
            this.draft = undefined;
            this.status = "Project tool settings saved.";
            this.refresh();
        } finally {
            this.busy = false;
        }
    }

    private check(edit: VersionEdit, workspace: WorkspaceRef, tools: ToolVersions): void {
        if (!vscode.workspace.isTrusted || !isDeepStrictEqual(workspace, this.current()?.workspace) ||
            !isDeepStrictEqual(edit.workspace, workspace) || edit.source !== tools.source || edit.revision !== tools.revision) {
            throw new Error("The selected project or tool declaration changed. Review it again.");
        }
    }

    private async apply(edit: VersionEdit, workspace: WorkspaceRef, tools: ToolVersions): Promise<void> {
        const uri = vscode.Uri.parse(edit.source);
        if (uri.scheme !== "file" || await realpath(uri.fsPath) !== uri.fsPath) {
            throw new Error("The authored declaration path changed. Review it again.");
        }
        const document = await vscode.workspace.openTextDocument(uri);
        const bytes = await vscode.workspace.fs.readFile(uri);
        const length = document.getText().length;
        this.check(edit, workspace, tools);
        if (document.isDirty || createHash("sha256").update(bytes).digest("hex") !== edit.revision ||
            !Number.isInteger(edit.start) || !Number.isInteger(edit.end) || edit.start < 0 ||
            edit.end < edit.start || edit.end > length) {
            throw new Error("Save or close modified source and review the current declaration again.");
        }
        const changes = new vscode.WorkspaceEdit();
        changes.replace(uri, new vscode.Range(document.positionAt(edit.start), document.positionAt(edit.end)), edit.replacement);
        if (!await vscode.workspace.applyEdit(changes) || !await document.save()) {
            throw new Error("The editor could not save the reviewed tool settings.");
        }
    }

    render(versions: ToolVersions): string {
        const chosen = versions.tools.find(tool => tool.toolId === this.selected);
        const current = this.draft ?? chosen ?? (this.selected === "" ? undefined : versions.tools[0]);
        const editable = versions.owner === "authored" && vscode.workspace.isTrusted;
        const selector = (versions.tools.length || editable) ? `<label class="setting">Tool<select data-tool-selection>
${versions.tools.map((tool, i) => `<option value="${i}" ${tool.toolId === current?.toolId ? "selected" : ""}>${escapeHtml(tool.toolId)}</option>`).join("")}
${editable ? `<option value="-1" ${!current || this.selected === "" ? "selected" : ""}>Add Tool</option>` : ""}</select></label>` : "";
        const status = this.status || versions.reason || (versions.tools.length ? "" : "No tools configured.");
        return `<p>${versions.owner === "gradle" ? "Published Gradle settings. Edit the owning Gradle source." :
            "Sarga selects the exact installed version during Run."}</p>${selector}
${editable || current ? form(current, editable && !this.busy, editable && (this.selected === "" || !current)) : ""}
${versions.source ? `<p>Source · ${escapeHtml(vscode.Uri.parse(versions.source).path.split("/").pop() ?? "")}</p>
<button data-action="tools-source">Open Source</button>` : ""}
<p role="status">${escapeHtml(status)}</p>`;
    }
}

function form(tool: ToolVersion | undefined, edit: boolean, add: boolean): string {
    const input = (label: string, name: string, value: string) =>
        `<label class="setting">${label}<input name="${name}" value="${escapeHtml(value)}" ${edit ? "" : "readonly"}></label>`;
    const path = tool?.executablePath ?? tool?.installationPath ?? "";
    const kind = tool?.executablePath ? "exe" : tool?.installationPath ? "root" : "";
    return `<form id="tool-settings" class="settings-fields">
${add ? input("Tool ID", "toolId", tool?.toolId ?? "") : `<input type="hidden" name="toolId" value="${escapeHtml(tool?.toolId ?? "")}">`}
${input("Minimum version", "minimum", tool?.minVersion ?? "")}
${input("Maximum version", "maximum", tool?.maxVersion ?? "")}
<label class="setting">Host path<select name="pathKind" ${edit ? "" : "disabled"}>
<option value="">Use Setup registrations</option><option value="exe" ${kind === "exe" ? "selected" : ""}>Executable path</option>
<option value="root" ${kind === "root" ? "selected" : ""}>Installation directory</option></select></label>
${input("Path", "path", path)}
${edit ? '<div><button type="submit">Review</button></div>' : ""}</form>`;
}

function describe(tool?: ToolVersion): string {
    if (!tool) return "No previous requirement.";
    return `${tool.toolId} · ${tool.minVersion} to ${tool.maxVersion}\n${tool.executablePath ?? tool.installationPath ?? "Use Setup registrations"}`;
}

function readDraft(fields: unknown): ToolVersion {
    if (!Array.isArray(fields) || fields.length !== 5 || !fields.every(value => typeof value === "string")) {
        throw new Error("Enter a tool, version bounds, and an optional host path.");
    }
    const [toolId, minVersion, maxVersion, kind, path] = fields.map(value => value.trim());
    if (kind && !path) throw new Error("Enter the selected host path or use Setup registrations.");
    return { toolId, minVersion, maxVersion, ...(kind === "exe" ? { executablePath: path } :
        kind === "root" ? { installationPath: path } : {}) };
}

export const toolSettingsScript = `
document.addEventListener("change", event => {
    if (event.target.matches("[data-tool-selection]")) host.postMessage({ action: "tools-select:" + event.target.value });
});
document.addEventListener("submit", event => {
    if (event.target.id !== "tool-settings") return;
    event.preventDefault();
    const form = new FormData(event.target);
    host.postMessage({ action: "tools-review:" + JSON.stringify(
        ["toolId", "minimum", "maximum", "pathKind", "path"].map(field => form.get(field))) });
});`;
