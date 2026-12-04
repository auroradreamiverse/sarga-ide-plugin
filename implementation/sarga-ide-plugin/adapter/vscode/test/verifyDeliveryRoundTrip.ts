import { strict as assert } from "node:assert";
import { createHash } from "node:crypto";
import { mkdir, readFile, readdir, writeFile } from "node:fs/promises";
import { join } from "node:path";
import * as vscode from "vscode";
import { chooseDialogButton, chooseQuickPickItem } from "./WorkbenchSelection";

export async function verifyDeliveryRoundTrip(root: vscode.Uri, portFile: string): Promise<void> {
    const exportRoot = join(root.fsPath, "host-test-local-export");
    await mkdir(exportRoot);
    const declaration = join(root.fsPath, "sarga.run.json");
    let original: Buffer | undefined;
    try {
        original = await readFile(declaration);
    } catch (failure) {
        if ((failure as NodeJS.ErrnoException).code !== "ENOENT") throw failure;
    }
    const run = original ? JSON.parse(original.toString("utf8")) : {};
    const channel = {
        id: "host-test-local", provider: "local", destination: "host-test-local-export", formats: ["sarga-plan-archive"],
    };
    await writeFile(declaration, JSON.stringify({ ...run, deliveryChannels: [...(run.deliveryChannels ?? []), channel] }, null, 2));

    await review(root, portFile, "Cancel");
    assert.deepEqual(await readdir(exportRoot), []);
    await review(root, portFile, "Approve");
    const published = await readdir(exportRoot);
    assert.equal(published.length, 1, "The approved review should export exactly one saved package.");
    const exported = join(exportRoot, published[0], "packages", "plan.jar");
    const receipt = JSON.parse(await readFile(join(exportRoot, published[0], "receipt.json"), "utf8"));
    assert.equal(receipt.id, published[0]);
    assert.equal(receipt.packages.length, 1);
    assert.equal(receipt.packages[0].name, "plan.jar");
    const digest = createHash("sha256").update(await readFile(exported)).digest("hex");
    assert.equal(digest, receipt.packages[0].digest);

    const status = vscode.commands.executeCommand("sarga.deliveryStatus", root);
    await chooseQuickPickItem(portFile, "Retained Sarga delivery", "host-test-local · published");
    await status;
    const view = vscode.window.activeTextEditor?.document;
    assert.equal(view?.uri.scheme, "sarga-evidence");
    assert.ok(view?.getText().includes(published[0]), "The review should reopen the exact provider receipt.");
    assert.deepEqual(await readdir(exportRoot), published);
}

async function review(root: vscode.Uri, portFile: string, decision: "Approve" | "Cancel"): Promise<void> {
    const submit = vscode.commands.executeCommand("sarga.reviewDelivery", root);
    await chooseQuickPickItem(portFile, "Distribution channel", "host-test-local");
    await chooseQuickPickItem(portFile, "Exact delivery outputs", "plan.jar", true);
    await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
    await chooseDialogButton(portFile, "Submit the reviewed outputs?", decision);
    await submit;
}
