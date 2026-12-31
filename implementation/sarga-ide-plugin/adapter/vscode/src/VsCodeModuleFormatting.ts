import { createHash } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type { TextEdit } from "vscode-languageclient/node";
import type { SargaRequests } from "./SargaRequests";
import type { WorkspaceRef } from "./SargaProtocol";
import { staleEdit, VsCodeEditReview } from "./VsCodeEditReview";
import type { VsCodeProjectTree } from "./VsCodeProjectTree";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";

interface FormatPreview {
    readonly workspace: WorkspaceRef;
    readonly files: readonly { readonly uri: string; readonly version?: number; readonly digest: string; readonly edits: TextEdit[] }[];
    readonly issues: readonly string[];
}

export class VsCodeModuleFormatting {
    constructor(private readonly projects: Pick<VsCodeSourceFeatures, "projectFor">,
        private readonly requests: Pick<SargaRequests, "read" | "command">) {}

    bind(tree: Pick<VsCodeProjectTree, "declaredFolderPaths" | "onDidChangeProjects" | "onDidChangeTreeData">): vscode.Disposable[] {
        const update = () => {
            const paths = tree.declaredFolderPaths;
            void vscode.commands.executeCommand("setContext", "sarga.projectFolderPaths", paths.roots);
            void vscode.commands.executeCommand("setContext", "sarga.moduleFolderPaths", paths.modules);
        };
        return [
            tree.onDidChangeProjects(update),
            tree.onDidChangeTreeData(item => { if (!item || item.kind === "project") update(); }),
            this.requests.command("sarga.formatModule", folder => this.format([folder], false, "Format Module")),
            this.requests.command("sarga.formatSelectedModules", (_folder, selected) =>
                this.format(Array.isArray(selected) ? selected : [], false, "Format Selected Modules")),
            this.requests.command("sarga.formatAllModules", folder => this.format([folder], true, "Format All Modules")),
        ];
    }

    async format(selection: readonly unknown[], all: boolean, title: string): Promise<void> {
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before formatting Sarga modules.");
        const folders = selection.filter((item): item is vscode.Uri => item instanceof vscode.Uri && item.scheme === "file" && !item.authority);
        if (!folders.length || folders.length !== selection.length) throw new Error("Select declared Sarga module folders.");
        const selected = await this.projects.projectFor(folders[0]);
        const workspace = selected?.project?.workspace;
        if (!workspace) throw new Error("Select the declared Sarga project.");
        const review = await this.requests.read<FormatPreview>("sarga/authoring/formatModules", {
            workspace, all, folders: [...new Set(folders.map(folder => folder.toString()))],
        });
        if (!isDeepStrictEqual(workspace, review.workspace)) throw staleEdit();
        const changes = await Promise.all(review.files.map(async file => {
            const uri = vscode.Uri.parse(file.uri);
            if (uri.scheme !== "file" || uri.authority || !uri.path.endsWith(".sarga")) throw staleEdit();
            const document = await vscode.workspace.openTextDocument(uri);
            const digest = createHash("sha256").update(document.getText().replaceAll("\r\n", "\n")).digest("hex");
            if (digest !== file.digest || (file.version != null && file.version !== document.version)) throw staleEdit();
            return { textDocument: { uri: document.uri.toString(), version: document.version }, edits: file.edits };
        }));
        if (!changes.length) {
            void vscode.window.showInformationMessage(review.issues.length ? review.issues.join("\n") : "Sarga found no formatting changes.");
            return;
        }
        const edit = VsCodeEditReview.from({ documentChanges: changes });
        if (!await edit.approve(title, undefined, review.issues)) return;
        const current = (await this.projects.projectFor(folders[0]))?.project?.workspace;
        if (!isDeepStrictEqual(workspace, current)) throw staleEdit();
        if (!await vscode.workspace.applyEdit(edit.workspaceEdit())) throw new Error("VS Code could not apply the reviewed formatting.");
    }
}
