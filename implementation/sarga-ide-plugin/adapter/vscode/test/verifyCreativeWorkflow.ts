import { strict as assert } from "node:assert";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import * as vscode from "vscode";
import { chooseDialogButton, chooseQuickPickItem } from "./WorkbenchSelection";
import { verifyBlenderRun } from "./verifyBlenderRun";
import { verifyDeliveryRoundTrip } from "./verifyDeliveryRoundTrip";

export async function verifyCreativeWorkflow(root: vscode.Uri, portFile: string): Promise<void> {
    const importApproval = chooseDialogButton(portFile, "Import the selected Sarga project?", "Approve");
    await Promise.all([importApproval, vscode.commands.executeCommand("sarga.importProject", root)]);
    await selectTarget(root, portFile, ":lotus-ring · main");
    await verifyPipeline(root, portFile);
    await selectTarget(root, portFile, ":lotus-ring-production · storyboards");
    await verifyStoryboard(root, portFile);
    await selectTarget(root, portFile, ":lotus-ring · component-band");
    await verifyBlenderRun(root, portFile);
    await verifyDeliveryRoundTrip(root, join(root.fsPath, "lotus-ring"), portFile);
}

async function selectTarget(root: vscode.Uri, portFile: string, target: string): Promise<void> {
    const select = chooseQuickPickItem(portFile, "Sarga target", target);
    await Promise.all([select, vscode.commands.executeCommand("sarga.selectTarget", root)]);
}

async function verifyPipeline(root: vscode.Uri, portFile: string): Promise<void> {
    const review = vscode.commands.executeCommand("sarga.viewPipeline", root);
    await chooseDialogButton(portFile, "Read the SDK pipeline catalogue?", "Approve");
    await chooseQuickPickItem(portFile, "Sarga pipeline", ":lotus-m1-studio-assets");
    await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
    await review;
    await expectWebviews(labels => labels.some(title => /studio.assets/i.test(title)), "the LotusRing pipeline");
}

async function verifyStoryboard(root: vscode.Uri, portFile: string): Promise<void> {
    const review = vscode.commands.executeCommand("sarga.openStoryboard", root);
    const title = "Lotus Diamond Ring Production";
    const hero = "Lotus diamond ring product hero";
    await chooseQuickPickItem(portFile, "Sarga storyboard", title);
    await chooseQuickPickItem(portFile, "Preview a storyboard", hero);
    await review;
    await expectWebviews(labels => labels.includes(title) && labels.includes(hero), "the storyboard and hero preview");
}

async function expectWebviews(matches: (labels: string[]) => boolean, expected: string): Promise<void> {
    const deadline = Date.now() + 10_000;
    while (Date.now() < deadline) {
        if (matches(webviewLabels())) return;
        await delay(50);
    }
    assert.fail(`Expected ${expected}. Open webviews: ${webviewLabels().join(", ")}`);
}

function webviewLabels(): string[] {
    return vscode.window.tabGroups.all.flatMap(group => group.tabs)
        .filter(tab => tab.input instanceof vscode.TabInputWebview)
        .map(tab => tab.label);
}
