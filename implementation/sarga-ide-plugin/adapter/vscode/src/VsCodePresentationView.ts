import { presentationResource } from "./CreativeProtocol";
import type { PresentationPlaybackSnapshot, PresentationViewRef, StoryboardView } from "./CreativeProtocol";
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

    panels(board: StoryboardView, entry?: string) {
        const panels = board.shots.map(shot => ({
            ...shot,
            source: shot.media[0]?.uri ? presentationResource(shot.media[0].uri) : undefined,
        }));
        if (!panels.length) throw new Error("The storyboard has no authored panels.");
        let index = Math.max(0, panels.findIndex(shot => shot.id === entry));
        const zoomBar = '<div class="storyboard-zoom" role="group" aria-label="Image zoom">' +
            '<button type="button" class="storyboard-icon" data-image-zoom="fit" title="Fit to viewer" aria-label="Fit to viewer">' +
            '<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">' +
            '<rect x="5" y="5" width="14" height="14" rx="2"/><path d="M3 3h4m-4 0v4m18-4h-4m4 0v4M3 21h4m-4 0v-4m18 4h-4m4 0v-4"/>' +
            '</svg></button><span class="storyboard-scale" aria-live="polite">Fit</span></div>';
        const markup = () => {
            const shot = panels[index];
            const caption = escapeHtml(shot.title);
            const view = shot.source ? `<img alt="${caption}" src="${escapeHtml(shot.source.href)}">` : "<p>No image for this panel.</p>";
            return `<h1>${escapeHtml(board.title)}</h1><figure>${view}</figure>` +
                `<nav aria-label="Storyboard panels">${shot.source ? zoomBar : ""}<button aria-label="Previous panel" data-action="previous"${index === 0 ? " disabled" : ""}>‹</button>` +
                ` <output aria-live="polite">${index + 1} / ${panels.length}</output> ` +
                `<button aria-label="Next panel" data-action="next"${index === panels.length - 1 ? " disabled" : ""}>›</button></nav>`;
        };
        return { html: markup(), navigate: (action: string) => {
            const next = index + (action === "previous" ? -1 : action === "next" ? 1 : 0);
            if (next === index || next < 0 || next >= panels.length) return undefined;
            index = next;
            return markup();
        }};
    }

    playback(title: string, lease: PresentationViewRef) {
        const uri = presentationResource(lease.viewUri);
        uri.searchParams.set("layout", "standalone");
        uri.searchParams.set("surface", "immersive");
        const source = escapeHtml(uri.href);
        return {
            html: `<h1>${escapeHtml(title)}</h1><iframe title="${escapeHtml(title)}" src="${source}" sandbox="allow-scripts allow-same-origin" allow="autoplay"></iframe>`,
            playback: lease.playback,
        };
    }

    release(lease: PresentationPlaybackSnapshot): void {
        void this.close(lease).catch(() => undefined);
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
