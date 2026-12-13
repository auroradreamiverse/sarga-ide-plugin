import type * as vscode from "vscode";
import type { PresentationPlaybackSnapshot } from "./CreativeProtocol";
import type { ReadOnlyViews } from "./ReadOnlyViews";

interface StoryboardContent {
    readonly html: string;
    readonly playback?: PresentationPlaybackSnapshot;
    readonly navigate?: (action: string) => string | undefined;
}

interface StoryboardPane {
    generation: number;
    content: StoryboardContent;
}

const prompt = { html: "<p>Select a storyboard in the Sarga sidebar.</p>" };

export class VsCodeStoryboardWorkspace {
    readonly panel: vscode.WebviewPanel;
    catalogueLoading = false;
    catalogueLoaded = false;
    private ready = false;
    private closed = false;
    private first = 0;
    private focused = 0;
    private split = false;
    private fullScreen = false;
    private changingFullScreen = false;
    private readonly panes: StoryboardPane[] = Array.from({ length: 2 }, () => ({ generation: 0, content: prompt }));

    constructor(views: Pick<ReadOnlyViews, "storyboardWorkspace">, private readonly release: (lease: PresentationPlaybackSnapshot) => void,
        private readonly display: (on: boolean) => Promise<void>, private readonly reportError: (failure: unknown) => void) {
        this.panel = views.storyboardWorkspace(action => this.interact(action));
        this.panel.onDidDispose(() => {
            this.closed = true;
            this.panes.forEach(pane => this.clear(pane));
            void this.setFullScreen(false);
        });
    }

    begin(): { pane: number; generation: number } {
        const pane = this.panes[this.focused];
        this.clear(pane);
        pane.content = { html: "<p role='status'>Loading storyboard…</p>" };
        this.panel.reveal(undefined, false);
        this.paint();
        return { pane: this.focused, generation: pane.generation };
    }

    replace(selection: { pane: number; generation: number }, content: StoryboardContent): void {
        const pane = this.panes[selection.pane];
        if (this.closed || selection.generation !== pane.generation) {
            if (content.playback) this.release(content.playback);
            return;
        }
        pane.content = content;
        this.paint();
    }

    catalogueStatus(html: string): void {
        const pane = this.panes[this.first];
        if (!this.closed && pane.generation === 0) {
            pane.content = { html };
            this.paint();
        }
    }

    private interact(action: string): void {
        if (action === "ready") {
            this.ready = true;
        } else if (action === "full-screen") {
            void this.setFullScreen(!this.fullScreen);
        } else if (action === "exit-full-screen") {
            void this.setFullScreen(false);
        } else if (action === "split" && !this.split) {
            this.split = true;
            this.focused = 1 - this.first;
        } else if (action === "single" && this.split) {
            this.split = false;
            this.clear(this.panes[1 - this.focused]);
            this.first = this.focused;
        } else {
            const match = /^(0|1):(focus|previous|next)$/u.exec(action);
            if (!match) return;
            const index = Number(match[1]);
            if (index !== this.first && !this.split) return;
            this.focused = index;
            const pane = this.panes[index];
            const html = pane.content.navigate?.(match[2]);
            if (html !== undefined) pane.content = { ...pane.content, html };
        }
        this.paint();
    }

    private async setFullScreen(on: boolean): Promise<void> {
        if (this.changingFullScreen || this.fullScreen === on) return;
        this.changingFullScreen = true;
        try {
            await this.display(on);
            this.fullScreen = on;
        } catch (failure) {
            this.reportError(failure);
        } finally {
            this.changingFullScreen = false;
        }
        if (this.closed && this.fullScreen && on) {
            await this.setFullScreen(false);
        } else if (!this.closed) {
            this.paint();
        }
    }

    private clear(pane: StoryboardPane): void {
        ++pane.generation;
        if (pane.content.playback) this.release(pane.content.playback);
        pane.content = prompt;
    }

    private paint(): void {
        if (this.ready) void this.panel.webview.postMessage({
            first: this.first, focused: this.focused, split: this.split, fullScreen: this.fullScreen, panes: this.panes.map(pane => pane.content.html),
        });
    }
}
