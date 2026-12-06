import { strict as assert } from "node:assert";
import { readFile } from "node:fs/promises";
import * as zlib from "node:zlib";
import * as vscode from "vscode";
import { assertDialog, assertQuickPickActions, assertWorkbenchNotification, chooseDialogButton, chooseQuickPickItem, fillInputBox } from "./WorkbenchSelection";

export async function verifyBlenderRun(root: vscode.Uri, portFile: string): Promise<void> {
    await verifyBandLaunchReview(root, portFile);
    await verifySavedBandConfiguration(root, portFile);
    const build = vscode.commands.executeCommand("sarga.build", root);
    await chooseQuickPickItem(portFile, "Sarga build action", "plan-archive");
    await chooseDialogButton(portFile, "Build the selected SDK action?", "Approve");
    await build;

    const run = vscode.commands.executeCommand("sarga.runExisting", root);
    await chooseQuickPickItem(portFile, "Exact saved build", "sarga-plan-archive");
    await chooseQuickPickItem(portFile, "Sarga run destination", "local-desktop");
    await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
    await run;

    const files = await vscode.workspace.findFiles(new vscode.RelativePattern(root, "**/final.blend"), null);
    assert.equal(files.length, 1, "The reviewed band should produce exactly one Blender output.");
    const bytes = await readFile(files[0].fsPath);
    const isZstd = bytes.subarray(0, 4).equals(Buffer.from([0x28, 0xb5, 0x2f, 0xfd]));
    const header = isZstd ? decompress(bytes) : bytes;
    assert.equal(header.subarray(0, 7).toString("ascii"), "BLENDER");
}

async function verifyBandLaunchReview(root: vscode.Uri, portFile: string): Promise<void> {
    const source = vscode.Uri.joinPath(root, "lotus-ring", "src", "main", "sarga", "artwork", "lotus", "assembly", "LotusRingModel.sarga");
    const editor = await vscode.window.showTextDocument(source);
    const model = editor.document.getText();
    const declaration = model.indexOf("class LotusBandPlan");
    assert.ok(declaration >= 0);
    const caret = editor.document.positionAt(declaration + "class ".length + 2);
    editor.selection = new vscode.Selection(caret, caret);

    const outputs = new vscode.RelativePattern(root, "**/final.blend");
    const prior = (await vscode.workspace.findFiles(outputs, null)).map(uri => uri.toString()).sort();
    const launch = vscode.commands.executeCommand("sarga.actions");
    await assertQuickPickActions(portFile, "Sarga Actions", ["Run This Entry", "Build and Run This Entry", "Build Owning Target"], []);
    await chooseQuickPickItem(portFile, "Sarga Actions", "Build and Run This Entry");
    await chooseQuickPickItem(portFile, "Sarga run destination", "local-desktop");
    await assertDialog(portFile, "Build the selected SDK action?", "component-band");
    await chooseDialogButton(portFile, "Build the selected SDK action?", "Approve");
    await assertDialog(portFile, "Run the selected Sarga target?", ":band");
    await assertDialog(portFile, "Run the selected Sarga target?", "main");
    await chooseDialogButton(portFile, "Run the selected Sarga target?", "Cancel");
    await launch;
    assert.equal(editor.document.getText(), model);
    assert.deepEqual((await vscode.workspace.findFiles(outputs, null)).map(uri => uri.toString()).sort(), prior);
}

async function verifySavedBandConfiguration(root: vscode.Uri, portFile: string): Promise<void> {
    const source = vscode.Uri.joinPath(root, "lotus-ring", "src", "main", "sarga", "artwork", "lotus", "assembly", "LotusRingModel.sarga");
    const editor = await vscode.window.showTextDocument(source);
    const original = editor.document.getText();
    const at = original.indexOf("class LotusBandPlan");
    assert.ok(at >= 0);
    const caret = editor.document.positionAt(at + "class ".length + 2);
    editor.selection = new vscode.Selection(caret, caret);

    const configuration = "LotusRing band review";
    const save = vscode.commands.executeCommand("sarga.saveRunConfiguration");
    await chooseQuickPickItem(portFile, "Sarga Run and Debug Entry", "Run :band · :lotus-ring · component-band · jvm · main");
    await chooseQuickPickItem(portFile, "Sarga run destination", "local-desktop");
    await fillInputBox(portFile, "Save Sarga Run Configuration", configuration);
    await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
    await Promise.all([save, assertWorkbenchNotification(portFile, `Saved Sarga configuration “${configuration}”.`)]);

    try {
        assert.ok(await editor.edit(edit => edit.insert(new vscode.Position(0, 0), "// Added during native configuration review.\n")));
        assert.ok(await editor.document.save());
        const native = vscode.commands.executeCommand("workbench.action.debug.selectandstart", "sarga", { noDebug: true });
        await chooseQuickPickItem(portFile, undefined, configuration);
        await assertDialog(portFile, `Review changes to “${configuration}”?`, "Source changed");
        await chooseDialogButton(portFile, `Review changes to “${configuration}”?`, "Cancel");
        await native;
        assert.ok(!vscode.debug.activeDebugSession);
    } finally {
        const range = new vscode.Range(new vscode.Position(0, 0), editor.document.positionAt(editor.document.getText().length));
        assert.ok(await editor.edit(edit => edit.replace(range, original)));
        assert.ok(await editor.document.save());
    }
}

function decompress(bytes: Buffer): Buffer {
    const node = zlib as typeof zlib & { zstdDecompressSync(input: Buffer): Buffer };
    return node.zstdDecompressSync(bytes);
}
