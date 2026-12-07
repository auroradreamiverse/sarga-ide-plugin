import { strict as assert } from "node:assert";
import { readFile, writeFile } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import * as vscode from "vscode";
import {
    assertDialog, assertQuickPickActions, assertWorkbenchNotification, chooseDialogButton, chooseQuickPickItem, fillInputBox,
} from "./WorkbenchSelection";

import { javaFixture, memberFixture, moveDestinationFixture, peerFixture, refactorFixture, reviewFixture } from "./AuthoringFixtures";

export async function verifySourceActions(root: vscode.Uri, java: vscode.Uri, portFile: string): Promise<void> {
    const source = vscode.Uri.joinPath(root, "src", "main", "sarga", "example");
    const review = await openSource(vscode.Uri.joinPath(source, "Review.sarga"));
    const peer = await openSource(vscode.Uri.joinPath(source, "Peer.sarga"));
    const editor = await vscode.window.showTextDocument(review);

    await organize(portFile, "Cancel");
    assert.equal(review.getText(), reviewFixture);

    const waiting = vscode.commands.executeCommand("sarga.actions");
    await chooseQuickPickItem(portFile, "Sarga Actions", "Organize Imports");
    await assertDialog(portFile, "Review Organize Imports", "import java.io.File");
    await editor.edit(builder => builder.insert(review.positionAt(review.getText().length), "// newer source\n"));
    await Promise.all([
        chooseDialogButton(portFile, "Review Organize Imports", "Apply"),
        assertWorkbenchNotification(portFile, "The selected Sarga source changed."),
    ]);
    await waiting;
    assert.ok(review.getText().includes("import java.io.File"));
    assert.ok(review.getText().includes("// newer source"));

    await organize(portFile, "Apply");
    assert.ok(!review.getText().includes("import java.io.File"));
    assert.ok(review.getText().includes("import java.net.URI as Url"));
    assert.equal(await readFile(review.uri.fsPath, "utf8"), reviewFixture);

    const peerEditor = await vscode.window.showTextDocument(peer);
    await peerEditor.edit(builder => builder.insert(peer.positionAt(peer.getText().length), "fun unsavedShade() = reviewShade()\n"));
    await vscode.window.showTextDocument(review);
    const definition = review.positionAt(review.getText().indexOf("reviewShade") + 1);
    editor.selection = new vscode.Selection(definition, definition);
    const callTree = vscode.commands.executeCommand("sarga.actions");
    await chooseQuickPickItem(portFile, "Sarga Actions", "Call Hierarchy");
    await callTree;
    const anchors = await vscode.commands.executeCommand<vscode.CallHierarchyItem[]>(
        "vscode.prepareCallHierarchy", review.uri, definition,
    );
    assert.equal(anchors?.length, 1);
    assert.ok(anchors?.[0]);
    const incoming = await vscode.commands.executeCommand<vscode.CallHierarchyIncomingCall[]>(
        "vscode.provideIncomingCalls", anchors[0],
    );
    const repeated = incoming?.find(call => call.from.name === "sameFileShades");
    const overlay = incoming?.find(call => call.from.name === "unsavedShade");
    assert.equal(repeated?.fromRanges.length, 2);
    assert.deepEqual(repeated?.fromRanges.map(range => review.getText(range)), ["reviewShade()", "reviewShade()"]);
    assert.equal(overlay?.from.uri.toString(), peer.uri.toString());
    assert.equal(overlay?.fromRanges.length, 1);
    assert.equal(overlay?.fromRanges.map(range => peer.getText(range)).join(), "reviewShade()");
    await vscode.commands.executeCommand("editor.closeCallHierarchy");

    const canceled = await rename(review, definition, portFile, "Cancel");
    assert.ok(!canceled || canceled.size === 0);
    assert.ok(review.getText().includes("fun reviewShade"));
    const reviewed = await rename(review, definition, portFile, "Apply");
    assert.ok(reviewed && reviewed.size === 2);
    assert.ok(await vscode.workspace.applyEdit(reviewed));
    assert.ok(review.getText().includes("fun toneShade"));
    assert.ok(peer.getText().includes("fun unsavedShade() = toneShade()"));
    assert.equal(await readFile(peer.uri.fsPath, "utf8"), peerFixture);
    const javaDocument = await openSource(java, "sarga-java");
    await vscode.window.showTextDocument(javaDocument);
    assert.equal(javaDocument.languageId, "sarga-java");
    const javaActions = await vscode.commands.executeCommand<vscode.CodeAction[]>(
        "vscode.executeCodeActionProvider", java, new vscode.Range(1, 0, 1, 0), "source.organizeImports", 0,
    );
    assert.deepEqual(javaActions ?? [], []);
    assert.equal(javaDocument.getText(), javaFixture);
    await verifyRefactors(source, portFile);
}

async function verifyRefactors(source: vscode.Uri, portFile: string): Promise<void> {
    const refactor = await openSource(vscode.Uri.joinPath(source, "Refactor.sarga"));
    const destination = await openSource(vscode.Uri.joinPath(source, "Destination.sarga"));
    const editor = await vscode.window.showTextDocument(refactor);
    selectText(editor, "3 + 4");
    const extract = vscode.commands.executeCommand("sarga.actions");
    await chooseQuickPickItem(portFile, "Sarga Actions", "Extract");
    await chooseQuickPickItem(portFile, "Extract Sarga Declaration", "Variable");
    await fillInputBox(portFile, "Name the extracted variable", "totalHeat");
    await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
    await chooseDialogButton(portFile, "Review Extract", "Apply");
    await extract;
    assert.ok(refactor.getText().includes("return totalHeat"));

    selectText(editor, "movableShade");
    const move = vscode.commands.executeCommand("sarga.actions");
    await chooseQuickPickItem(portFile, "Sarga Actions", "Move");
    await chooseQuickPickItem(portFile, "Move Sarga Declaration", destination.fileName);
    await assertDialog(portFile, "Review Move", destination.fileName);
    await chooseDialogButton(portFile, "Review Move", "Apply");
    await move;
    assert.ok(!refactor.getText().includes("movableShade"));
    assert.ok(destination.getText().includes("private fun movableShade() = 9"));
    assert.equal(await readFile(destination.fileName, "utf8"), moveDestinationFixture);

    selectText(editor, "radius", true);
    const inline = vscode.commands.executeCommand("sarga.actions");
    await chooseQuickPickItem(portFile, "Sarga Actions", "Inline");
    await chooseQuickPickItem(portFile, "Inline Sarga Symbol", "All uses in scope");
    await chooseDialogButton(portFile, "Review Inline", "Apply");
    await inline;
    assert.ok(refactor.getText().includes('return ("studio" as kotlin.String)'));
    assert.equal(await readFile(refactor.fileName, "utf8"), refactorFixture);

    const members = vscode.Uri.joinPath(source, "Members.sarga");
    await writeFile(members.fsPath, memberFixture);
    const memberDoc = await openSource(members);
    const memberEditor = await vscode.window.showTextDocument(memberDoc);
    selectText(memberEditor, "DefaultLighting");
    const generate = vscode.commands.executeCommand("sarga.actions");
    await chooseQuickPickItem(portFile, "Sarga Actions", "Generate Members");
    await chooseQuickPickItem(portFile, "Generate Sarga Members", "shade", true);
    await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
    await chooseDialogButton(portFile, "Review Generate Members", "Apply");
    await generate;
    assert.ok(memberDoc.getText().includes("override fun shade(): Int"));
}

function selectText(editor: vscode.TextEditor, snippet: string, last = false): void {
    const text = editor.document.getText();
    const at = last ? text.lastIndexOf(snippet) : text.indexOf(snippet);
    assert.ok(at >= 0);
    editor.selection = new vscode.Selection(editor.document.positionAt(at), editor.document.positionAt(at + snippet.length));
}

async function organize(portFile: string, button: string): Promise<void> {
    const command = vscode.commands.executeCommand("sarga.actions");
    await assertQuickPickActions(portFile, "Sarga Actions", ["Organize Imports", "Rename"], []);
    await chooseQuickPickItem(portFile, "Sarga Actions", "Organize Imports");
    await chooseDialogButton(portFile, "Review Organize Imports", button);
    await command;
}

async function rename(document: vscode.TextDocument, position: vscode.Position, portFile: string,
    button: string): Promise<vscode.WorkspaceEdit | undefined> {
    const command = vscode.commands.executeCommand<vscode.WorkspaceEdit>(
        "vscode.executeDocumentRenameProvider", document.uri, position, "toneShade",
    );
    await chooseDialogButton(portFile, "Review Rename Sarga Symbol", button);
    return command;
}


async function openSource(uri: vscode.Uri, language = "sarga-kotlin"): Promise<vscode.TextDocument> {
    await vscode.workspace.openTextDocument(uri);
    const deadline = Date.now() + 10_000;
    while (Date.now() < deadline) {
        const document = vscode.workspace.textDocuments.find(doc =>
            doc.uri.toString() === uri.toString() && doc.languageId === language);
        if (document) return document;
        await delay(50);
    }
    throw new Error(`The registered Sarga source did not open as ${language}: ${uri.fsPath}`);
}
