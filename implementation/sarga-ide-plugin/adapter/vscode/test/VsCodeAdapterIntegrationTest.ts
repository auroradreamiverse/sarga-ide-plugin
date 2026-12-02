import { strict as assert } from "node:assert";
import { writeFile } from "node:fs/promises";
import { join } from "node:path";
import * as vscode from "vscode";

export async function run(): Promise<void> {
    const folders = vscode.workspace.workspaceFolders ?? [];
    assert.equal(folders.length, 2);
    const kotlin = folders[0].uri.fsPath;
    const java = folders[1].uri.fsPath;
    const source = vscode.Uri.file(join(kotlin, "Turntable.sarga"));
    const other = vscode.Uri.file(join(java, "Arena.sarga"));
    const plugin = vscode.extensions.getExtension("auroradreamiverse.sarga-ide-plugin");
    assert.ok(plugin);
    await plugin.activate();
    await vscode.workspace.openTextDocument(source);
    await vscode.workspace.openTextDocument(other);
    await waitFor(() => languageOf(source) === "sarga-kotlin" && languageOf(other) === "sarga-java");
    const contributed = await vscode.commands.getCommands(true);
    for (const command of ["sarga.newProject", "sarga.debugGame", "sarga.discoverTests", "sarga.openStoryboard"]) {
        assert.ok(contributed.includes(command), command);
    }

    await writeFile(join(kotlin, "gradle.properties"), "sarga.dialect=java\n");
    await waitFor(() => languageOf(source) === "sarga-java");
    assert.equal(languageOf(other), "sarga-java");
}

function languageOf(uri: vscode.Uri): string | undefined {
    return vscode.workspace.textDocuments.find(document => document.uri.toString() === uri.toString())?.languageId;
}

async function waitFor(condition: () => boolean): Promise<void> {
    const deadline = Date.now() + 20_000;
    while (!condition()) {
        if (Date.now() >= deadline) assert.fail("The VS Code project language mode did not update.");
        await new Promise(resolve => setTimeout(resolve, 50));
    }
}
