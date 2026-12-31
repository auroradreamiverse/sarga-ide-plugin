import { join } from "node:path";
import * as vscode from "vscode";
import { chooseQuickPickItem } from "./WorkbenchSelection";
import { verifySavedBandConfiguration } from "./verifySavedBandConfiguration";
import { verifyDeliveryRoundTrip } from "./verifyDeliveryRoundTrip";

export async function verifyCreativeWorkflow(root: vscode.Uri, portFile: string): Promise<void> {
    await selectTarget(root, portFile, ":lotus-ring · component-band");
    await verifySavedBandConfiguration(root, portFile);
    await verifyDeliveryRoundTrip(root, join(root.fsPath, "lotus-ring"), portFile);
}

async function selectTarget(root: vscode.Uri, portFile: string, target: string): Promise<void> {
    const select = chooseQuickPickItem(portFile, "Sarga target", target);
    await Promise.all([select, vscode.commands.executeCommand("sarga.selectTarget", root)]);
}
