import { access, realpath } from "node:fs/promises";
import { basename, dirname, join } from "node:path";
import * as vscode from "vscode";
import { hasPresentationStoryboards, PresentationProvisioning } from "./PresentationProvisioning";

/** Connects local storyboard discovery and trusted workspace activation to the bundled installer. */
export class VsCodePresentationActivation {
    private readonly assets: string;
    private openedGallery = false;

    constructor(context: vscode.ExtensionContext) {
        this.assets = context.asAbsolutePath("presentation");
    }

    async ensure(root: string): Promise<void> {
        const uri = vscode.Uri.parse(root);
        if (uri.scheme !== "file" || uri.authority) return;
        const path = await realpath(uri.fsPath);
        if (!await hasPresentationStoryboards(path)) return;
        if (!vscode.workspace.isTrusted) throw new Error("Trust this workspace to open its storyboards.");
        // The editor can live under a relocated extensions directory. Resolve its
        // installation before the verifier checks paths inside the signed bundle.
        const installation = await realpath(dirname(this.assets));
        await new PresentationProvisioning(join(installation, basename(this.assets))).ensure(path);
    }

    bind(open: (root: vscode.Uri) => Promise<void>, report: (error: unknown) => void): vscode.Disposable[] {
        const discover = () => { void this.openFirst(open).catch(report); };
        discover();
        return [
            vscode.workspace.onDidGrantWorkspaceTrust(discover),
            vscode.workspace.onDidChangeWorkspaceFolders(discover),
        ];
    }

    private async openFirst(open: (root: vscode.Uri) => Promise<void>): Promise<void> {
        if (this.openedGallery || !vscode.workspace.isTrusted || process.platform !== "darwin" || process.arch !== "arm64") return;
        try {
            await access(join(this.assets, "trust.json"));
        } catch (error) {
            if ((error as NodeJS.ErrnoException).code === "ENOENT") return;
            throw error;
        }
        for (const { uri } of vscode.workspace.workspaceFolders ?? []) {
            if (uri.scheme !== "file" || uri.authority) continue;
            const canonical = await realpath(uri.fsPath);
            const projects = await hasPresentationStoryboards(canonical) ? [canonical] : (await vscode.workspace.findFiles(
                new vscode.RelativePattern(uri, "**/src/main/storyboards/library.yaml"), "**/{node_modules,.git,build}/**",
            )).map(file => dirname(dirname(dirname(dirname(file.fsPath))))).sort();
            for (const path of new Set(projects)) {
                if (!await hasPresentationStoryboards(path)) continue;
                if (this.openedGallery) return;
                this.openedGallery = true;
                try {
                    await open(vscode.Uri.file(path));
                    return;
                } catch (error) {
                    this.openedGallery = false;
                    throw error;
                }
            }
        }
    }
}
