import { strict as assert } from "node:assert";
import { readFile } from "node:fs/promises";
import * as zlib from "node:zlib";
import * as vscode from "vscode";
import { chooseDialogButton, chooseQuickPickItem } from "./WorkbenchSelection";

export async function verifyBlenderRun(root: vscode.Uri, portFile: string): Promise<void> {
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

function decompress(bytes: Buffer): Buffer {
    const node = zlib as typeof zlib & { zstdDecompressSync(input: Buffer): Buffer };
    return node.zstdDecompressSync(bytes);
}
