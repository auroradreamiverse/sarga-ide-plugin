import { strict as assert } from "node:assert";
import { verifyDebugStartup } from "./verifyDebugStartup";
import { verifyRuntimeInspection } from "./verifyRuntimeInspection";
import { writeFile } from "node:fs/promises";
import { join } from "node:path";
import * as vscode from "vscode";

export async function run(): Promise<void> {
    const folders = vscode.workspace.workspaceFolders ?? [];
    assert.equal(folders.length, 2);
    const kotlin = folders[0].uri.fsPath;
    const java = folders[1].uri.fsPath;
    await verifyRuntimeInspection(folders[0].uri, process.env.SARGA_TEST_EDITOR_PORT_FILE);
    const source = vscode.Uri.file(join(kotlin, "Turntable.sarga"));
    const other = vscode.Uri.file(join(java, "Arena.sarga"));
    const plugin = vscode.extensions.getExtension("auroradreamiverse.sarga-ide-plugin");
    assert.ok(plugin);
    await plugin.activate();
    const expectedVersion = process.env.SARGA_EDITOR_PACKAGE_VERSION;
    if (expectedVersion) assert.equal(plugin.packageJSON.version, expectedVersion);
    await vscode.workspace.openTextDocument(source);
    await vscode.workspace.openTextDocument(other);
    await waitFor(() => languageOf(source) === "sarga-kotlin" && languageOf(other) === "sarga-java");
    const manual = vscode.Uri.file(join(kotlin, "Reference.sarga"));
    await writeFile(manual.fsPath, "Reference measurements\n");
    const document = await vscode.workspace.openTextDocument(manual);
    await waitFor(() => languageOf(manual) === "sarga-kotlin");
    await vscode.languages.setTextDocumentLanguage(document, "plaintext");
    await verifyEditorBreakpoint(source);
    await verifyEditorBreakpoint(other);
    const contributed = await vscode.commands.getCommands(true);
    for (const command of [
        "sarga.newProject", "sarga.debugGame", "sarga.stopRun", "sarga.discoverTests", "sarga.openStoryboard",
        "sarga.reviewDelivery", "sarga.deliveryStatus",
    ]) {
        assert.ok(contributed.includes(command), command);
    }

    if (expectedVersion) {
        for (const uri of [source, other]) {
            const suggestions = await vscode.commands.executeCommand<vscode.CompletionList>(
                "vscode.executeCompletionItemProvider", uri, new vscode.Position(0, 0)
            );
            assert.ok(suggestions && Array.isArray(suggestions.items), `Missing completion result for ${uri.fsPath}`);
        }
        await verifyDebugStartup(plugin.extensionPath, folders[0].uri);
    }

    const properties = join(kotlin, "gradle.properties");
    await writeFile(properties, "sarga.dialect=kotlin,java\n");
    await waitFor(() => languageOf(source) === "sarga");
    assert.equal(languageOf(other), "sarga-java");
    await writeFile(properties, "sarga.dialect=java\n");
    await waitFor(() => languageOf(source) === "sarga-java");
    assert.equal(languageOf(other), "sarga-java");
    assert.equal(languageOf(manual), "plaintext");
}

async function verifyEditorBreakpoint(uri: vscode.Uri): Promise<void> {
    const line = new vscode.Range(0, 0, 0, 0);
    const editor = await vscode.window.showTextDocument(uri, { selection: line });
    const breakpointAtLine = () => vscode.debug.breakpoints.find(breakpoint =>
        breakpoint instanceof vscode.SourceBreakpoint && breakpoint.location.uri.toString() === uri.toString() &&
        breakpoint.location.range.start.line === line.start.line
    );
    assert.equal(breakpointAtLine(), undefined);
    try {
        await vscode.commands.executeCommand("workbench.action.focusActiveEditorGroup");
        await waitFor(() => vscode.window.activeTextEditor?.document.uri.toString() === uri.toString());
        await vscode.commands.executeCommand("editor.debug.action.toggleBreakpoint");
        const reported = vscode.debug.breakpoints.map(breakpoint =>
            breakpoint instanceof vscode.SourceBreakpoint
                ? [breakpoint.location.uri.toString(), breakpoint.location.range.start.line]
                : breakpoint.id,
        );
        await waitFor(() => breakpointAtLine() !== undefined,
            `Toggle Breakpoint failed for ${editor.document.languageId}: ${JSON.stringify(reported)}`);
    } finally {
        const breakpoint = breakpointAtLine();
        if (breakpoint) vscode.debug.removeBreakpoints([breakpoint]);
    }
}

function languageOf(uri: vscode.Uri): string | undefined {
    return vscode.workspace.textDocuments.find(document => document.uri.toString() === uri.toString())?.languageId;
}

async function waitFor(condition: () => boolean, message = "The VS Code project language mode did not update."): Promise<void> {
    const deadline = Date.now() + 20_000;
    while (!condition()) {
        if (Date.now() >= deadline) assert.fail(message);
        await new Promise(resolve => setTimeout(resolve, 50));
    }
}
