import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { Emitter } from "vscode-jsonrpc/node";
import type { URI } from "vscode-uri";
import { until } from "./EditorPrompts";

type DomWindow = Window & typeof globalThis;
const { JSDOM } = require("jsdom") as {
    JSDOM: new(html: string, options: { runScripts: "outside-only"; pretendToBeVisual: boolean }) => { window: DomWindow };
};
const panels = new Set<EditorPanel>();

export class EditorPanel {
    private readonly disposed = new Emitter<void>();
    private readonly messages = new Emitter<unknown>();
    private dom?: DomWindow;
    private markup = "";
    readonly onDidDispose = this.disposed.event;
    readonly webview = {
        cspSource: "file:",
        asWebviewUri: (uri: URI) => uri,
        onDidReceiveMessage: this.messages.event,
        postMessage: (data: unknown) => {
            const dom = this.dom;
            if (!dom) return Promise.resolve(false);
            dom.dispatchEvent(new dom.MessageEvent("message", { data }));
            return Promise.resolve(true);
        },
        get html() { return this.getMarkup(); },
        set html(value: string) { this.setMarkup(value); },
        getMarkup: () => this.markup,
        setMarkup: (value: string) => {
            this.markup = value;
            this.dom?.close();
            this.dom = undefined;
        },
    };

    constructor(readonly label: string, editorTab = true) {
        if (editorTab) panels.add(this);
    }

    show(): void {
        // A local sidebar has no workbench window to focus.
    }

    reveal(): void {
        // This fixture has no native workbench window to focus.
    }

    evaluate(condition: string): unknown {
        if (!this.dom) {
            const { window } = new JSDOM(this.markup, { runScripts: "outside-only", pretendToBeVisual: true });
            this.dom = window;
            window.document.body.style.setProperty("--vscode-editor-background", "#202020");
            let state: unknown;
            Object.assign(window, { acquireVsCodeApi: () => ({
                getState: () => state,
                setState: (value: unknown) => { state = value; },
                postMessage: (message: unknown) => this.messages.fire(message),
            }) });
            defineMediaProperties(window);
            const scripts = window.document.querySelectorAll<HTMLScriptElement>("script[nonce][src]");
            for (const inline of window.document.querySelectorAll<HTMLScriptElement>("script[nonce]:not([src])")) {
                window.eval(inline.textContent ?? "");
            }
            for (const script of scripts) {
                window.eval(`${readFileSync(fileURLToPath(script.src), "utf8")}\n//# sourceURL=${script.src}`);
            }
        }
        return this.dom.eval(condition);
    }

    dispose(): void {
        panels.delete(this);
        this.dom?.close();
        this.disposed.fire();
        this.messages.dispose();
        this.disposed.dispose();
    }
}

function bytes(uri: string): Buffer | undefined {
    try { return readFileSync(fileURLToPath(uri)); }
    catch { return undefined; }
}

// jsdom presents the real markup and runs the player script. Media metadata is read from the same
// local fixture files because jsdom has no raster decoder or media engine.
function defineMediaProperties(window: DomWindow): void {
    Object.defineProperty(window.HTMLImageElement.prototype, "naturalWidth", {
        get(this: HTMLImageElement) {
            const image = bytes(this.src);
            return image && image.length >= 24 && image.subarray(1, 4).toString() === "PNG" ? image.readUInt32BE(16) : 0;
        },
    });
    const wavDuration = (media: HTMLMediaElement) => {
        const wav = bytes(media.src);
        return wav && wav.length >= 44 && wav.subarray(0, 4).toString() === "RIFF"
            ? wav.readUInt32LE(40) / wav.readUInt32LE(28) : Number.NaN;
    };
    Object.defineProperties(window.HTMLMediaElement.prototype, {
        duration: { get(this: HTMLMediaElement) { return wavDuration(this); } },
        readyState: { get(this: HTMLMediaElement) { return Number.isFinite(wavDuration(this)) ? 1 : 0; } },
    });
}

export async function assertWebview(_port: string, title: string, condition: string): Promise<void> {
    await until(() => [...panels].reverse().find(panel => panel.label === title)?.evaluate(condition) ? true : undefined,
        `${title} webview condition ${condition.trim().slice(0, 180)}`);
}

export function webviewTabs(): readonly EditorPanel[] {
    return [...panels];
}

export function closeWebviews(): void {
    for (const panel of [...panels]) panel.dispose();
}
