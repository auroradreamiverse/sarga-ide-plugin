import { presentationResource } from "./CreativeProtocol";
import type { PresentationPlaybackSnapshot, PresentationViewRef } from "./CreativeProtocol";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import type { SargaRequests } from "./SargaRequests";
import type { WorkspaceRef } from "./SargaProtocol";

/** Hosts only the verified Presentation lease and releases playback when its tab closes. */
export class VsCodePresentationView {
    constructor(private readonly requests: Pick<SargaRequests, "read">, private readonly views: ReadOnlyViews) {}

    async open(title: string, workspace: WorkspaceRef, lease: PresentationViewRef): Promise<void> {
        if (lease.board.session.workspace.id !== workspace.id ||
            lease.board.session.workspace.root !== workspace.root ||
            lease.board.session.workspace.revision !== workspace.revision) {
            throw new Error("The Presentation view belongs to another workspace revision.");
        }
        const uri = presentationResource(lease.viewUri);
        const source = escapeHtml(uri.href);
        const label = escapeHtml(title);
        if (!lease.playback) {
            this.views.presentationPanel(title, `<img alt="${label}" src="${source}">`, [uri.origin]);
            return;
        }

        const fallback = `<a href="${source}" target="_blank" rel="noopener noreferrer">Open Presentation in browser</a>`;
        const body = `${fallback}<iframe title="${label}" src="${source}" sandbox="allow-scripts allow-same-origin" allow="autoplay"></iframe>`;
        const panel = this.views.presentationPanel(title, body, [uri.origin]);
        const playback = lease.playback;
        panel.onDidDispose(() => { void this.close(playback).catch(() => undefined); });
    }

    openVideo(title: string, raw: string): void {
        const uri = presentationResource(raw);
        this.views.presentationPanel(title,
            `<video aria-label="${escapeHtml(title)}" controls src="${escapeHtml(uri.href)}"></video>`, [uri.origin]);
    }

    private async close(lease: PresentationPlaybackSnapshot): Promise<void> {
        const method = "sarga/storyboards/playback";
        for (let attempt = 0; attempt < 2; attempt++) {
            const current = await this.requests.read<PresentationPlaybackSnapshot>(method, { ref: lease.ref, kind: "snapshot" });
            try {
                await this.requests.read(method, {
                    ref: lease.ref, kind: "close", expectedStateRevision: current.stateRevision,
                });
                return;
            } catch (failure) {
                if (!(failure instanceof Error) || !failure.message.includes("PLAYBACK_STATE_STALE")) throw failure;
            }
        }
    }
}
