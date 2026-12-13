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
        this.openPanel(title, content, roots, preserveFocus);
    }

    storyboardPlayer(title: string, content: (webview: vscode.Webview) => string,
        roots: readonly vscode.Uri[], script: vscode.Uri,
        receive?: (message: unknown, webview: vscode.Webview, cancellation: vscode.CancellationToken) => void): void {
        this.openPanel(title, content, [...roots, script.with({ path: posix.dirname(script.path) })], false, { script, receive });
    }

    presentationPanel(title: string, content: string, origins: readonly string[], active = true,
        interaction?: (action: string) => void, clientScript = ""): vscode.WebviewPanel {
        const panel = vscode.window.createWebviewPanel("sarga.presentation", title, {
            viewColumn: interaction ? vscode.ViewColumn.Active : vscode.ViewColumn.Beside, preserveFocus: !active,
        }, { enableScripts: active || !!interaction, retainContextWhenHidden: active, localResourceRoots: [] });
        this.panels.add(panel);
        panel.onDidDispose(() => this.panels.delete(panel));
        if (interaction) {
            const listener = panel.webview.onDidReceiveMessage(message => {
                if (typeof message?.action === "string") interaction(message.action);
            });
            panel.onDidDispose(() => listener.dispose());
        }
        this.updatePresentationPanel(panel, title, content, origins, !!interaction, clientScript);
        return panel;
    }

    storyboardWorkspace(interaction: (action: string) => void): vscode.WebviewPanel {
        const script = `
const player = document.querySelector("#storyboard-player");
const split = player.querySelector("#storyboard-split");
const fullScreen = player.querySelector("#storyboard-full-screen");
const panes = Array.from(player.querySelectorAll("[data-pane]"));
const previous = [];
window.addEventListener("message", event => {
    const state = event.data;
    if (!Array.isArray(state?.panes)) return;
    player.classList.toggle("comparison", state.split);
    player.classList.toggle("full-screen", state.fullScreen);
    fullScreen.textContent = state.fullScreen ? "Exit Full Screen" : "Full Screen";
    fullScreen.setAttribute("aria-pressed", state.fullScreen);
    split.textContent = state.split ? "Single view" : "Split view";
    split.dataset.action = state.split ? "single" : "split";
    panes.forEach((pane, index) => {
        pane.style.order = index === state.first ? 0 : 1;
        pane.hidden = !state.split && index !== state.first;
        pane.classList.toggle("focused", index === state.focused);
        const focus = pane.querySelector("header button");
        focus.hidden = !state.split;
        focus.textContent = index === state.first ? "Left storyboard" : "Right storyboard";
        focus.setAttribute("aria-pressed", index === state.focused);
        if (previous[index] === state.panes[index]) return;
        const body = pane.querySelector(".storyboard-content");
        const focused = body.contains(document.activeElement) && document.activeElement?.dataset.action;
        body.innerHTML = state.panes[index];
        previous[index] = state.panes[index];
        if (focused === "previous" || focused === "next") body.querySelector('[data-action="' + focused + '"]')?.focus();
    });
});
player.addEventListener("pointerdown", event => {
    const pane = event.target.closest("[data-pane]");
    if (pane) host.postMessage({ action: pane.dataset.pane + ":focus" });
});
window.addEventListener("blur", () => {
    const pane = document.activeElement?.closest("[data-pane]");
    if (pane && document.activeElement?.tagName === "IFRAME") host.postMessage({ action: pane.dataset.pane + ":focus" });
});
document.addEventListener("keydown", event => {
    if (event.key === "Escape" && player.classList.contains("full-screen")) {
        event.preventDefault();
        event.stopPropagation();
        host.postMessage({ action: "exit-full-screen" });
    }
});
host.postMessage({ action: "ready" });`;
        const pane = (index: number) => `<section class="storyboard-pane" data-pane="${index}"${index ? " hidden" : ""}>
<header><button type="button" data-action="focus" hidden></button></header><div class="storyboard-content"></div></section>`;
        const content = `<section id="storyboard-player" aria-label="Storyboard Player">
<div class="storyboard-toolbar"><button type="button" id="storyboard-split" data-action="split">Split view</button>
<button type="button" id="storyboard-full-screen" data-action="full-screen" aria-pressed="false">Full Screen</button></div>
<div class="storyboard-panes">${pane(0)}${pane(1)}</div></section>`;
        return this.presentationPanel("Storyboard Player", content,
            ["http://127.0.0.1:*", "http://[::1]:*"], true, interaction, script);
    }

    updatePresentationPanel(panel: vscode.WebviewPanel, title: string, content: string, origins: readonly string[],
        interactive = false, clientScript = ""): void {
        const sources = [...new Set(origins)].map(escapeHtml).join(" ");
        const policy = sources ? `frame-src ${sources}; img-src ${sources}; media-src ${sources};` : "";
        const nonce = interactive ? randomUUID().replaceAll("-", "") : undefined;
        const script = nonce ? `<script nonce="${nonce}">
const host = acquireVsCodeApi();
document.addEventListener("click", event => {
    const button = event.target.closest("button[data-action]");
    if (button) {
        const pane = button.closest("[data-pane]");
        const action = pane ? pane.dataset.pane + ":" + button.dataset.action : button.dataset.action;
        host.postMessage({ action });
    }
});
${clientScript}
</script>` : "";
        panel.webview.html = `<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src ${nonce ? `'nonce-${nonce}'` : "'none'"}; ${policy} style-src 'unsafe-inline';">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>${escapeHtml(title)}</title>
<style>
body { background: var(--vscode-editor-background); color: var(--vscode-editor-foreground); font-family: var(--vscode-font-family); }
main { margin: 1rem; } a { color: var(--vscode-textLink-foreground); }
iframe { border: 0; width: 100%; height: 82vh; color-scheme: light dark; }
img, video { max-width: 100%; max-height: 72vh; }
figure { margin: 0; min-height: 50vh; display: grid; place-items: center; gap: .6rem; padding: 1rem; background: var(--vscode-editor-background); border: 1px solid var(--vscode-panel-border); }
nav { display: flex; justify-content: center; align-items: center; gap: .8rem; margin-top: .8rem; }
article { border-top: 1px solid var(--vscode-panel-border); }
article button { display: flex; justify-content: space-between; gap: 1rem; text-align: left; width: 100%; padding: .8rem; }
button { font: inherit; color: var(--vscode-button-secondaryForeground); background: var(--vscode-button-secondaryBackground); border: 0; padding: .5rem .85rem; cursor: pointer; }
button:hover { background: var(--vscode-button-secondaryHoverBackground); }
.storyboard-toolbar { display: flex; justify-content: flex-end; gap: .5rem; margin-bottom: .75rem; }
.storyboard-panes { display: flex; gap: .75rem; }
.storyboard-pane { flex: 1 1 0; min-width: 0; }
.comparison .storyboard-pane { padding: .5rem; border: 1px solid var(--vscode-panel-border); border-radius: .35rem; }
.comparison .storyboard-pane.focused { border-color: var(--vscode-focusBorder); }
.storyboard-pane h1 { margin: .65rem 0; font-size: 1rem; }
.storyboard-pane iframe { height: min(74vh, 60rem); }
.storyboard-pane figure { border: 0; padding: 0; }
.storyboard-pane img { max-height: 62vh; }
#storyboard-player.full-screen { position: fixed; inset: 0; overflow: auto; padding: 1rem; background: var(--vscode-editor-background); }
#storyboard-player.full-screen iframe { height: calc(100vh - 7rem); }

small { color: var(--vscode-descriptionForeground); }
</style></head><body><main>${content}</main>${script}</body></html>`;
    }

    private openPanel(title: string, content: (webview: vscode.Webview) => string, roots: readonly vscode.Uri[], preserveFocus: boolean,
        player?: {
            readonly script: vscode.Uri;
            readonly receive?: (message: unknown, webview: vscode.Webview, cancellation: vscode.CancellationToken) => void;
        }): void {
        const localResourceRoots = [...new Map(roots.map(root => [root.toString(), root])).values()];
        const panel = vscode.window.createWebviewPanel("sarga.preview", title, { viewColumn: vscode.ViewColumn.Beside, preserveFocus }, {
            enableScripts: !!player,
            localResourceRoots,
        });
        this.panels.add(panel);
        panel.onDidDispose(() => this.panels.delete(panel));
        const receive = player?.receive;
        if (receive) {
            const lifetime = new vscode.CancellationTokenSource();
            const subscription = panel.webview.onDidReceiveMessage(message => receive(message, panel.webview, lifetime.token));
            panel.onDidDispose(() => {
                subscription.dispose();
                lifetime.cancel();
                lifetime.dispose();
            });
        }
        const source = escapeHtml(panel.webview.cspSource);
        const nonce = player ? randomUUID().replaceAll("-", "") : undefined;
        const scriptPolicy = nonce ? ` script-src 'nonce-${nonce}';` : "";
        const scriptTag = player ? `<script nonce="${nonce}" src="${escapeHtml(panel.webview.asWebviewUri(player.script).toString())}"></script>` : "";
        panel.webview.html = `<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src ${source}; media-src ${source}; style-src 'unsafe-inline';${scriptPolicy}">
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
.storyboard-controls { display: flex; flex-wrap: wrap; align-items: center; gap: .75rem; margin-block: 1rem; }
.storyboard-controls button { background: var(--vscode-button-background); color: var(--vscode-button-foreground); border: 1px solid var(--vscode-button-border, transparent); padding: .3rem .6rem; font: inherit; }
.storyboard-controls button:hover { background: var(--vscode-button-hoverBackground); }
.storyboard-controls :focus-visible { outline: 1px solid var(--vscode-focusBorder); outline-offset: 2px; }
.storyboard-controls input { flex: 1 1 12rem; accent-color: var(--vscode-button-background); }
.storyboard-clock { font-variant-numeric: tabular-nums; }
.storyboard-status { min-height: 1.4em; color: var(--vscode-descriptionForeground); }
</style></head><body><main><h1>${escapeHtml(title)}</h1>${content(panel.webview)}</main>${scriptTag}</body></html>`;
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
