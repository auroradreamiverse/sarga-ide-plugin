import { access, realpath } from "node:fs/promises";
import { basename, dirname, join } from "node:path";
import * as vscode from "vscode";
import { hasPresentationStoryboards, PresentationProvisioning } from "./PresentationProvisioning";

/** Connects local storyboard discovery and trusted workspace activation to the bundled installer. */
export class VsCodePresentationActivation {
    private readonly assets: string;
    private warming?: Promise<void>;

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

    bind(report: (error: unknown) => void): vscode.Disposable[] {
        const provision = () => this.warmOpenFolders(report);
        return [
            vscode.workspace.onDidGrantWorkspaceTrust(provision),
            vscode.workspace.onDidChangeWorkspaceFolders(provision),
        ];
    }

    warmOpenFolders(report: (error: unknown) => void): void {
        if (this.warming) return;
        this.warming = this.provisionOpenFolders(report).catch(report).finally(() => { this.warming = undefined; });
    }

    async provisionOpenFolders(report: (error: unknown) => void): Promise<void> {
        if (!vscode.workspace.isTrusted || process.platform !== "darwin" || process.arch !== "arm64") return;
        try {
            await access(join(this.assets, "trust.json"));
        } catch (error) {
            if ((error as NodeJS.ErrnoException).code !== "ENOENT") report(error);
            return;
        }
        for (const { uri } of vscode.workspace.workspaceFolders ?? []) {
            if (uri.scheme !== "file" || uri.authority) continue;
            try {
                const canonical = await realpath(uri.fsPath);
                if (await hasPresentationStoryboards(canonical)) {
                    await this.ensure(vscode.Uri.file(canonical).toString());
                } else {
                    // Warm one runtime. Opening a catalogue checks that owner's exact release.
                    const [library] = await vscode.workspace.findFiles(
                        new vscode.RelativePattern(vscode.Uri.file(canonical), "**/src/main/storyboards/library.yaml"),
                        "**/{node_modules,.git,build,ide-fixtures}/**",
                        1,
                    );
                    if (library) await this.ensure(vscode.Uri.file(dirname(dirname(dirname(dirname(library.fsPath))))).toString());
                }
            } catch (error) {
                report(error);
            }
        }
    }
}
