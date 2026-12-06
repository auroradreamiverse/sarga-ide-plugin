import { isAbsolute, posix, relative, sep } from "node:path";
import * as vscode from "vscode";
import type { MediaRange, MediaRequest, MediaTimebase, MediaView, SavedStoryboardPreview, StoryboardShot, StoryboardView } from "./CreativeProtocol";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import type { ArtefactRef } from "./SargaProtocol";
import type { SargaRequests } from "./SargaRequests";

type BoardMarkup = (webview: vscode.Webview) => string;

export class StoryboardPlayback {
    constructor(
        private readonly requests: Pick<SargaRequests, "read">,
        private readonly views: ReadOnlyViews,
        private readonly script: vscode.Uri,
    ) {}

    async open(board: StoryboardView, shot: StoryboardShot | undefined, markup: BoardMarkup,
        images: readonly vscode.Uri[], choose: boolean): Promise<void> {
        const title = shot?.title ?? board.title;
        const previews = storyboardPreviews(board, shot);
        const options = previews.filter(({ source }) => !imageFormat(source.format));
        const sheets = previews.flatMap(({ source }) => {
            const uri = imageFormat(source.format) && localUri(source.uri);
            return uri ? [{ uri, label: source.receiptId ?? posix.basename(uri.path) }] : [];
        });
        const selected = choose && options.length > 1 ? (await vscode.window.showQuickPick(options.map(option => ({
            label: option.title, description: `${option.source.format} · ${option.evidence.profileId}`,
            detail: option.source.receiptId ?? option.source.uri, option,
        })), { title: "Saved storyboard media" }))?.option : options[0];
        if (choose && options.length > 1 && !selected) return;
        const tracks = storyboardTracks(previews, shot ? [shot] : board.shots);
        const content = (webview: vscode.Webview) => `${tracks}${markup(webview)}${storyboardSheets(sheets, webview)}`;
        const artwork = [...images, ...sheets.map(sheet => sheet.uri)];
        const showStatic = (message?: string) => this.views.panel(title, webview =>
            `${message ? `<p role="status">${escapeHtml(message)}</p>` : ""}${content(webview)}`, artwork);
        const source = selected?.source;
        const target = source?.target ?? board.board.target;
        if (!selected || !source || !target) {
            showStatic(choose && !sheets.length ? "No current playable media was published for this storyboard selection." : undefined);
            return;
        }
        const request: MediaRequest = { target, source };
        try {
            const view = source.receiptId ? await this.requests.read<MediaView>("sarga/media/preview", request) : undefined;
            if (view && !sameSource(source, view.source)) throw new Error("Sarga returned a different media source.");
            const evidence = selected.evidence;
            const file = localUri(view && view.resource === view.preview?.uri ? view.resource :
                !source.receiptId ? source.uri : undefined);
            const kind = file && mediaKind(view?.preview?.format ?? source.format, file.path);
            const details = `<p>${escapeHtml([selected.title, source.receiptId ?? source.uri, evidence.profileId, evidence.actionRevision].join(" · "))}</p>`;
            const roots = artwork.map(parent);
            if (file && kind) {
                this.views.storyboardPlayer(title, webview =>
                    `${playerMarkup({ mode: "media" }, `<${kind} preload="metadata" src="${escapeHtml(webview.asWebviewUri(file).toString())}"></${kind}>`)}
${details}${content(webview)}`, [...roots, parent(file)], this.script);
                return;
            }
            const bundle = localUri(source.uri);
            const profile = view?.profile;
            const variant = view?.metadata.pass;
            const timeline = playbackTimeline(view?.timebase ?? evidence.timebase, view?.availableRanges ?? evidence.ranges);
            if (!timeline || !bundle || source.format !== "unreal.storyboard.media" || !source.receiptId || !profile || !variant ||
                (view.metadata.mediaAvailability && view.metadata.mediaAvailability !== "available")) {
                showStatic(view?.diagnostics[0]?.message ?? "The saved preview has no playable media or verified frame range.");
                return;
            }
            let pending: vscode.CancellationTokenSource | undefined;
            this.views.storyboardPlayer(title, webview =>
                `${playerMarkup({ mode: "frames", timeline }, '<img data-frame hidden alt="">')}
${details}${missingFrames(timeline)}${content(webview)}`, [...roots, bundle], this.script,
            (message, webview, lifetime) => {
                const frame = playbackFrameRequest(message, timeline);
                if (!frame) return;
                pending?.cancel();
                const current = new vscode.CancellationTokenSource();
                const disposed = lifetime.onCancellationRequested(() => current.cancel());
                pending = current;
                void this.openFrame(frame, { ...request, profile, variant }, bundle, webview, current.token).finally(() => {
                    if (pending === current) pending = undefined;
                    disposed.dispose();
                    current.dispose();
                });
            });
        } catch (failure) {
            showStatic(failure instanceof Error ? failure.message : "The saved preview is unavailable.");
        }
    }

    private async openFrame(selection: SargaStoryboardPlayer.OpenFrame, request: MediaRequest,
        bundle: vscode.Uri, webview: vscode.Webview, cancellation: vscode.CancellationToken): Promise<void> {
        const reply: SargaStoryboardPlayer.FrameResult = {
            type: "storyboard.frame.result", request: selection.request, frame: selection.frame,
        };
        try {
            const view = await this.requests.read<MediaView>("sarga/media/preview", {
                ...request, firstFrame: selection.frame, lastFrame: selection.frame,
            }, cancellation);
            if (cancellation.isCancellationRequested) return;
            const file = localUri(view.resource);
            const member = file && relative(bundle.fsPath, file.fsPath);
            if (!sameSource(request.source, view.source) || !view.preview || !imageFormat(view.preview.format) ||
                view.preview.uri !== view.resource || !file || !member || isAbsolute(member) || member === ".." ||
                member.startsWith(`..${sep}`)) {
                throw new Error("The requested frame has no verified image.");
            }
            void webview.postMessage({ ...reply, uri: webview.asWebviewUri(file).toString() });
        } catch {
            if (!cancellation.isCancellationRequested) {
                void webview.postMessage({ ...reply, message: `Frame ${selection.frame} is unavailable.` });
            }
        }
    }
}

function storyboardPreviews(board: StoryboardView, shot?: StoryboardShot) {
    if (shot) return attachmentPreviews(board.revision, shot.title, shot.savedPreviews, shot.media, shot.id);
    return [
        ...attachmentPreviews(board.revision, board.title, board.savedPreviews, board.outputs),
        ...board.shots.flatMap(entry => attachmentPreviews(board.revision, entry.title, entry.savedPreviews, entry.media, entry.id)),
    ];
}

function attachmentPreviews(revision: string, title: string, saved: readonly SavedStoryboardPreview[] | undefined,
    attachments: readonly ArtefactRef[], shotId?: string) {
    return (saved ?? []).flatMap(evidence => {
        if (evidence.availability !== "current" || evidence.boardRevision !== revision ||
            (evidence.shotId ?? undefined) !== shotId) return [];
        const { content } = evidence;
        const source = attachments.find(ref => ref.receiptId === content.receiptId && ref.identity === content.digest &&
            ref.uri === content.uri && (!content.format || ref.format === content.format));
        return source && localUri(source.uri) ? [{ source, evidence, title }] : [];
    });
}

function storyboardTracks(previews: ReturnType<typeof storyboardPreviews>, shots: readonly StoryboardShot[]): string {
    const rows = [
        ...previews.map(({ source, evidence, title }) =>
            `${mediaKind(source.format, vscode.Uri.parse(source.uri).path) ?? "Media"} · ${title} · ${evidence.profileId} · ${source.receiptId ?? source.uri}`),
        ...shots.flatMap(shot => (shot.resolvedCues ?? []).map(cue => `${cue.trackId} · ${cue.cueId} · tick ${cue.tick}`)),
    ];
    return rows.length ? `<section aria-label="Storyboard tracks"><h2>Tracks</h2><ul>${rows.map(row =>
        `<li>${escapeHtml(row)}</li>`).join("")}</ul></section>` : "";
}

function storyboardSheets(sheets: readonly { readonly uri: vscode.Uri; readonly label: string }[], webview: vscode.Webview): string {
    if (!sheets.length) return "";
    return `<section aria-label="Saved storyboard sheets"><h2>Saved sheets</h2>
<nav aria-label="Saved sheet navigation"><ol>${sheets.map((sheet, index) =>
    `<li><a href="#sheet-${index}">${escapeHtml(sheet.label)}</a></li>`).join("")}</ol></nav>
${sheets.map((sheet, index) => `<figure id="sheet-${index}"><img loading="lazy"
src="${escapeHtml(webview.asWebviewUri(sheet.uri).toString())}" alt="${escapeHtml(sheet.label)}"></figure>`).join("")}</section>`;
}

function playerMarkup(model: SargaStoryboardPlayer.Model, visual: string): string {
    return `<section aria-label="Saved storyboard player" data-storyboard-player="${escapeHtml(JSON.stringify(model))}">
${visual}
<div class="storyboard-controls"><button type="button" data-play>Play</button>
<input type="range" min="0" max="0" step="0.001" value="0" aria-label="Seek" data-seek disabled>
<output class="storyboard-clock" aria-label="Timecode" data-timecode>00:00:00.000</output></div>
<p class="storyboard-status" role="status" data-status></p></section>`;
}

function missingFrames(timeline: SargaStoryboardPlayer.Timeline): string {
    const gaps = timeline.available.slice(1).map((range, index) => {
        const start = timeline.available[index].endExclusive;
        return start < range.start ? `<li>Frames ${start}–${range.start - 1} unavailable</li>` : "";
    }).join("");
    return gaps ? `<ul aria-label="Missing frames">${gaps}</ul>` : "";
}

export function playbackTimeline(clock?: MediaTimebase, ranges?: readonly MediaRange[]): SargaStoryboardPlayer.Timeline | undefined {
    if (clock?.unit !== "frames" || !Number.isSafeInteger(clock.numerator) || !Number.isSafeInteger(clock.denominator) ||
        clock.numerator <= 0 || clock.denominator <= 0 || !ranges?.length) return undefined;
    const available = ranges.map(({ start, endExclusive, unit }) => ({ start, endExclusive, unit }))
        .sort((left, right) => left.start - right.start);
    if (available.some((range, index) => range.unit !== "frames" || !Number.isSafeInteger(range.start) ||
        !Number.isSafeInteger(range.endExclusive) || range.start >= range.endExclusive ||
        (index > 0 && available[index - 1].endExclusive > range.start))) return undefined;
    const start = available[0].start;
    const endExclusive = available[available.length - 1].endExclusive;
    return Number.isSafeInteger(endExclusive - start) ? {
        start, endExclusive, secondsPerFrame: clock.numerator / clock.denominator, available,
    } : undefined;
}

export function playbackFrameRequest(message: unknown, timeline: SargaStoryboardPlayer.Timeline): SargaStoryboardPlayer.OpenFrame | undefined {
    if (typeof message !== "object" || message === null) return undefined;
    const { type, frame, request } = message as Partial<SargaStoryboardPlayer.OpenFrame>;
    if (type !== "storyboard.frame.open" || typeof request !== "number" || !Number.isSafeInteger(request) || request <= 0 ||
        typeof frame !== "number" || !Number.isSafeInteger(frame) ||
        !timeline.available.some(range => range.start <= frame && frame < range.endExclusive)) return undefined;
    return { type, request, frame };
}

function localUri(value?: string): vscode.Uri | undefined {
    const uri = value ? vscode.Uri.parse(value) : undefined;
    return uri?.scheme === "file" && !uri.authority && !uri.query && !uri.fragment && isAbsolute(uri.fsPath) ? uri : undefined;
}

function parent(uri: vscode.Uri): vscode.Uri {
    return uri.with({ path: posix.dirname(uri.path) });
}

function sameSource(expected: ArtefactRef, actual: ArtefactRef): boolean {
    return actual.receiptId === expected.receiptId && actual.identity === expected.identity &&
        actual.uri === expected.uri && actual.format === expected.format;
}

function imageFormat(format: string): boolean {
    return /^(?:image\/)?(?:png|jpe?g|webp)$/iu.test(format);
}

function mediaKind(format: string, path: string): "video" | "audio" | undefined {
    const extension = path.split(".").pop()?.toLowerCase();
    if (format.startsWith("video/") || ["mp4", "mov", "webm", "ogv"].includes(extension ?? "")) return "video";
    if (format.startsWith("audio/") || ["wav", "mp3", "m4a", "aac", "ogg", "oga", "flac", "aiff"].includes(extension ?? "")) return "audio";
    return undefined;
}
