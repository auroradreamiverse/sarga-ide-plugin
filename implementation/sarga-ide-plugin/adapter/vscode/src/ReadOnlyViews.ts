import { createHash, randomUUID } from "node:crypto";
import { posix } from "node:path";
import * as vscode from "vscode";
import type { SourceSpan } from "./ActionContextProtocol";

export class ReadOnlyViews implements vscode.Disposable {
    private readonly text = new Map<string, string>();
    private readonly panels = new Set<vscode.WebviewPanel>();
    private readonly subscriptions: vscode.Disposable[];

    constructor() {
        this.subscriptions = [
            vscode.workspace.registerTextDocumentContentProvider("sarga-evidence", {
                provideTextDocumentContent: uri => this.text.get(uri.toString()),
            }),
            vscode.languages.registerDocumentLinkProvider({ scheme: "sarga-evidence" }, {
                provideDocumentLinks: document => {
                    const links: vscode.DocumentLink[] = [];
                    for (const match of document.getText().matchAll(/file:\/\/[^\s<>"']+/gu)) {
                        const uri = vscode.Uri.parse(match[0]);
                        if (uri.scheme !== "file" || uri.authority) continue;
                        const start = document.positionAt(match.index);
                        const end = document.positionAt(match.index + match[0].length);
                        links.push(new vscode.DocumentLink(new vscode.Range(start, end), uri));
                    }
                    return links;
                },
            }),
            vscode.workspace.onDidCloseTextDocument(document => {
                if (document.uri.scheme === "sarga-evidence") this.text.delete(document.uri.toString());
            }),
        ];
    }

    async open(title: string, value: string, preserveFocus = false): Promise<void> {
        const path = title.replace(/[^\p{L}\p{N}_. -]/gu, "-") || "Sarga";
        const uri = vscode.Uri.from({ scheme: "sarga-evidence", path: `/${path}`, query: randomUUID() });
        this.text.set(uri.toString(), value);
        try {
            const document = await vscode.workspace.openTextDocument(uri);
            await vscode.window.showTextDocument(document, { preview: true, preserveFocus });
        } catch (failure) {
            this.text.delete(uri.toString());
            throw failure;
        }
    }

    async openSource(resource: string, source?: SourceSpan): Promise<void> {
        const uri = vscode.Uri.parse(resource);
        if (uri.scheme !== "file" || uri.authority) throw new Error("Sarga did not report a local producing source.");
        const document = await vscode.workspace.openTextDocument(uri);
        const digest = source?.contentDigest;
        const current = !document.isDirty && (!digest ||
            createHash("sha256").update(await vscode.workspace.fs.readFile(uri)).digest("hex") === digest);
        const offsets = current ? source?.range : undefined;
        const selection = offsets && new vscode.Range(document.positionAt(offsets.start), document.positionAt(offsets.end));
        await vscode.window.showTextDocument(document, { selection });
        if (source && !current) void vscode.window.showInformationMessage("The recorded producing range belongs to an earlier revision of this source.");
    }

    panel(title: string, content: (webview: vscode.Webview) => string, resource?: vscode.Uri | readonly vscode.Uri[], preserveFocus = false): void {
        const sources = resource instanceof vscode.Uri ? [resource] : resource ?? [];
        const roots = sources.filter(uri => uri.scheme === "file" && !uri.authority).map(uri => uri.with({ path: posix.dirname(uri.path) }));
        const localResourceRoots = [...new Map(roots.map(root => [root.toString(), root])).values()];
        const panel = vscode.window.createWebviewPanel("sarga.preview", title, { viewColumn: vscode.ViewColumn.Beside, preserveFocus }, {
            enableScripts: false,
            localResourceRoots,
        });
        this.panels.add(panel);
        panel.onDidDispose(() => this.panels.delete(panel));
        const source = escapeHtml(panel.webview.cspSource);
        panel.webview.html = `<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src ${source}; media-src ${source}; style-src 'unsafe-inline';">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${escapeHtml(title)}</title>
<style>
body { background: var(--vscode-editor-background); color: var(--vscode-editor-foreground); font-family: var(--vscode-font-family); padding: 1.5rem; }
a { color: var(--vscode-textLink-foreground); }
a:focus-visible { outline: 1px solid var(--vscode-focusBorder); }
article, th, td { padding: .6rem; border: 1px solid var(--vscode-panel-border); text-align: left; }
nav, ol { margin-bottom: 1rem; } article + article { margin-top: .75rem; }
.connections { list-style: none; padding: 0; }
.connections li { display: flex; flex-wrap: wrap; align-items: center; gap: .6rem; padding: .3rem 0; }
.connections a { border: 1px solid var(--vscode-panel-border); padding: .25rem .5rem; }
table { border-collapse: collapse; width: 100%; } code { overflow-wrap: anywhere; }
img, video, audio { max-width: 100%; }
.storyboard-thumbnail { width: min(100%, 30rem); height: auto; }
</style></head><body><main><h1>${escapeHtml(title)}</h1>${content(panel.webview)}</main></body></html>`;
    }

    dispose(): void {
        for (const resource of this.subscriptions) resource.dispose();
        for (const panel of this.panels) panel.dispose();
        this.text.clear();
    }
}

export function escapeHtml(value: string): string {
    return value.replace(/[&<>"']/g, char => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[char] ?? char));
}
