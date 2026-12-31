import * as vscode from "vscode";
import { TextDocumentEdit } from "vscode-languageclient/node";
import type { WorkspaceEdit as ProtocolEdit } from "vscode-languageclient/node";

interface PlannedFile {
    readonly document: vscode.TextDocument;
    readonly version: number;
    readonly edits: readonly vscode.TextEdit[];
}

/** Reviews the SDK's exact versioned text changes before handing them back to the editor. */
export class VsCodeEditReview {
    constructor(private readonly files: readonly PlannedFile[]) {}

    static from(edit: ProtocolEdit): VsCodeEditReview {
        if (!edit.documentChanges?.length && edit.changes && Object.keys(edit.changes).length) {
            throw new Error("Sarga returned an edit without document versions.");
        }
        const uris = new Set<string>();
        const files = (edit.documentChanges ?? []).map(change => {
            if (!TextDocumentEdit.is(change) || change.textDocument.version === null) {
                throw new Error("Sarga returned a change outside the reviewable source documents.");
            }
            const { uri, version } = change.textDocument;
            const key = vscode.Uri.parse(uri).toString();
            const document = vscode.workspace.textDocuments.find(file => file.uri.toString() === key);
            if (!document || document.isClosed || document.version !== version || uris.has(key)) throw staleEdit();
            uris.add(key);
            const edits = change.edits.map(edit => {
                const { start, end } = edit.range;
                const range = new vscode.Range(start.line, start.character, end.line, end.character);
                if (!range.start.isEqual(new vscode.Position(start.line, start.character)) ||
                    !document.validateRange(range).isEqual(range)) throw staleEdit();
                return new vscode.TextEdit(range, edit.newText);
            });
            return { document, version, edits };
        });
        return new VsCodeEditReview(files);
    }

    async approve(title: string, token?: vscode.CancellationToken, issues: readonly string[] = []): Promise<boolean> {
        if (token?.isCancellationRequested || !this.files.length) return false;
        const details = this.files.map(({ document, edits }) => [
            document.uri.fsPath,
            ...edits.map(edit => [
                `Line ${edit.range.start.line + 1}, column ${edit.range.start.character + 1}`,
                `Before: ${document.getText(edit.range) || "(empty)"}`,
                `After: ${edit.newText || "(remove)"}`,
            ].join("\n")),
        ].join("\n")).join("\n\n");
        const detail = [details, issues.join("\n")].filter(Boolean).join("\n\n");
        const selected = await vscode.window.showInformationMessage(`Review ${title}`, { modal: true, detail }, "Apply");
        return selected === "Apply" && !token?.isCancellationRequested;
    }

    workspaceEdit(): vscode.WorkspaceEdit {
        const edit = new vscode.WorkspaceEdit();
        for (const { document, version, edits } of this.files) {
            if (document.isClosed || document.version !== version) throw staleEdit();
            edit.set(document.uri, [...edits]);
        }
        return edit;
    }
}

export function staleEdit(): Error {
    return new Error("The selected Sarga source changed. Open the action again to review the current edits.");
}
