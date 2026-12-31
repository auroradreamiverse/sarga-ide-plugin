import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import { assertDialog, assertWorkbenchNotification, chooseDialogButton, chooseQuickPickItem, fillInputBox } from "./WorkbenchSelection";

export async function verifySavedBandConfiguration(root: vscode.Uri, portFile: string): Promise<void> {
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
