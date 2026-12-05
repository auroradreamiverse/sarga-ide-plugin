import * as vscode from "vscode";
import { VsCodeAdapter } from "./VsCodeAdapter";

let adapter: VsCodeAdapter | undefined;

export async function activate(context: vscode.ExtensionContext): Promise<void> {
    const current = new VsCodeAdapter(context);
    try {
        await current.activate();
        adapter = current;
    } catch (failure) {
        await current.dispose();
        throw failure;
    }
}

export async function deactivate(): Promise<void> {
    const current = adapter;
    adapter = undefined;
    await current?.dispose();
}
