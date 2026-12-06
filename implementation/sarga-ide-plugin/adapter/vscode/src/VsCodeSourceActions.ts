import { isAbsolute, relative, sep } from "node:path";
import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type { WorkspaceEdit as ProtocolEdit } from "vscode-languageclient/node";
import type { ActionSource, SourceSpan } from "./ActionContextProtocol";
import type { Diagnostic, TargetRef } from "./SargaProtocol";
import { diagnosticMessage } from "./SargaRequests";
import type { SargaRequests } from "./SargaRequests";
import type { ContextualActionHandler, ContextualActionInvocation } from "./VsCodeContextualActions";
import { staleEdit, VsCodeEditReview } from "./VsCodeEditReview";
import { sameTreeTarget } from "./VsCodeProjectTree";
import type { VsCodeSourceFeatures } from "./VsCodeSourceFeatures";

const commands = [
    ["source.definition", "editor.action.revealDefinition"],
    ["source.type", "editor.action.goToTypeDefinition"],
    ["source.implementation", "editor.action.goToImplementation"],
    ["source.references", "editor.action.goToReferences"],
    ["source.type-hierarchy", "editor.showTypeHierarchy"],
    ["source.call-hierarchy", "editor.showCallHierarchy"],
    ["source.quick-fix", "editor.action.quickFix"],
    ["source.rename", "editor.action.rename"],
] as const;

const editActions = [
    ["source.organize-imports", "organizeImports"],
    ["source.extract", "extract"],
    ["source.inline", "inline"],
    ["source.move", "move"],
    ["source.generate-members", "generateMembers"],
] as const;

export function isSourceEditorAction(id: string): boolean {
    return id === "source.format" || commands.some(([action]) => action === id) || editActions.some(([action]) => action === id);
}

interface EditContext {
    readonly symbol?: { readonly symbolId?: string };
    readonly candidates: readonly { readonly kind: string; readonly id: string; readonly label: string; readonly symbolId: string }[];
}

interface EditSelection {
    readonly declarationKind?: "variable" | "function";
    readonly name?: string;
    readonly symbolId?: string;
    readonly usage?: "selected" | "allInScope";
    readonly destination?: SourceSpan;
    readonly typeSymbolId?: string;
    readonly memberIds?: readonly string[];
    readonly reviewedPreviewRevision?: string;
}

interface EditPreview {
    readonly edit: ProtocolEdit;
    readonly revision?: string;
    readonly diagnostics: readonly Diagnostic[];
}

/** Uses native source commands and requests SDK previews for edits needing additional input. */
export class VsCodeSourceActions {
    constructor(
        private readonly requests: Pick<SargaRequests, "read">,
        private readonly projects: Pick<VsCodeSourceFeatures, "projectFor">,
    ) {}

    handlers(): [string, ContextualActionHandler][] {
        const native: [string, ContextualActionHandler][] = commands.map(([id, command]) =>
            [id, async invocation => {
                currentEditor(invocation);
                await vscode.commands.executeCommand(command);
            }]);
        return [
            ...native,
            ["source.format", async invocation => {
                const { editor } = currentEditor(invocation);
                await vscode.commands.executeCommand(editor.selection.isEmpty ? "editor.action.formatDocument" : "editor.action.formatSelection");
            }],
            ...editActions.map(([id, action]): [string, ContextualActionHandler] => [id, invocation => this.edit(invocation, action)]),
        ];
    }

    private async edit(invocation: ContextualActionInvocation,
        action: typeof editActions[number][1]): Promise<void> {
        const { editor, source } = currentEditor(invocation);
        const target = invocation.candidate?.target;
        if (!target) throw new Error("Select the active Sarga target for this document.");
        const selection = await this.editSelection(action, source, target);
        if (!selection) return;
        currentEditor(invocation);
        const range = action === "organizeImports" ? { start: 0, end: editor.document.getText().length } : source.range;
        const request = { ...source, range, action, selection, target };
        const preview = await this.requests.read<EditPreview>("sarga/authoring/editPreview", request);
        const failure = preview.diagnostics.filter(diagnostic => diagnostic.severity === "error");
        if (failure.length) throw new Error(diagnosticMessage(failure));
        const edit = VsCodeEditReview.from(preview.edit);
        if (!await edit.approve(invocation.action.label)) return;
        if (editor.document.isClosed || source.version !== editor.document.version) throw staleEdit();
        if (action === "organizeImports" && !preview.revision) throw staleEdit();
        const confirmed = await this.requests.read<EditPreview>("sarga/authoring/editPreview", action === "organizeImports"
            ? { ...request, selection: { reviewedPreviewRevision: preview.revision } } : request);
        if (!isDeepStrictEqual(confirmed, preview)) throw staleEdit();
        if (!await vscode.workspace.applyEdit(edit.workspaceEdit())) throw new Error("VS Code could not apply the reviewed Sarga edit.");
    }

    private async editSelection(action: string, source: ActionSource, target: TargetRef): Promise<EditSelection | undefined> {
        if (action === "organizeImports") return {};
        if (action === "extract") {
            const kind = await vscode.window.showQuickPick([
                { label: "Variable", declarationKind: "variable" },
                { label: "Function", declarationKind: "function" },
            ] as const, { title: "Extract Sarga Declaration" });
            if (!kind) return undefined;
            const name = await vscode.window.showInputBox({
                title: `Name the extracted ${kind.declarationKind}`,
                validateInput: value => value.trim() ? undefined : "Enter a declaration name.",
            });
            return name?.trim() ? { declarationKind: kind.declarationKind, name: name.trim() } : undefined;
        }
        const context = await this.requests.read<EditContext>("sarga/authoring/editContext", { ...source, target });
        if (action === "generateMembers") {
            const candidates = context.candidates.filter(choice => choice.kind === "generateMembers");
            if (!candidates.length) throw new Error("Sarga found no members to generate at the selection.");
            const selected = await vscode.window.showQuickPick(candidates.map(choice => ({ label: choice.label, choice })), {
                title: "Generate Sarga Members", canPickMany: true,
            });
            if (!selected?.length) return undefined;
            const typeSymbolId = selected[0].choice.symbolId;
            if (selected.some(item => item.choice.symbolId !== typeSymbolId)) throw new Error("Select members of one Sarga type.");
            return { typeSymbolId, memberIds: selected.map(item => item.choice.id) };
        }
        const symbolId = context.symbol?.symbolId;
        if (!symbolId) throw new Error("Select a Sarga symbol for this action.");
        if (action === "inline") {
            const usage = await vscode.window.showQuickPick([
                { label: "Selected use", value: "selected" },
                { label: "All uses in scope", value: "allInScope" },
            ] as const, { title: "Inline Sarga Symbol" });
            return usage && { symbolId, usage: usage.value };
        }
        const project = (await this.projects.projectFor(vscode.Uri.parse(source.uri)))?.project;
        const model = project?.targets.find(choice => sameTreeTarget(choice.ref, target));
        const roots = model?.sources.map(uri => vscode.Uri.parse(uri).fsPath) ?? [];
        const documents = vscode.workspace.textDocuments.filter(document =>
            document.uri.scheme === "file" && document.uri.path.toLowerCase().endsWith(".sarga") &&
            roots.some(root => {
                const child = relative(root, document.uri.fsPath);
                return child && !isAbsolute(child) && child !== ".." && !child.startsWith(`..${sep}`);
            }));
        if (!documents.length) throw new Error("Open a destination file in the selected Sarga target.");
        const destination = await vscode.window.showQuickPick(documents.map(document => {
                const end = document.getText().length;
                return { label: document.fileName, description: "End of file", destination: {
                    uri: document.uri.toString(), revision: document.version, range: { start: end, end },
                } };
            }), { title: "Move Sarga Declaration" });
        return destination && { symbolId, destination: destination.destination };
    }
}

function currentEditor(invocation: ContextualActionInvocation): { editor: vscode.TextEditor; source: ActionSource } {
    const subject = invocation.selection.subject;
    const editor = vscode.window.activeTextEditor;
    if (!("source" in subject) || !editor || editor.document.isClosed ||
        editor.document.uri.toString() !== subject.source.uri || editor.document.version !== subject.source.version ||
        editor.document.offsetAt(editor.selection.start) !== subject.source.range.start ||
        editor.document.offsetAt(editor.selection.end) !== subject.source.range.end) throw staleEdit();
    return { editor, source: subject.source };
}
