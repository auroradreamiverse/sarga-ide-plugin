import { resolve } from "node:path";
import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type { PresentationBoardRef, PresentationReceiptOutput, PresentationReceiptRef, PresentationTimingSelection,
    PresentationViewRef, PresentationWorkspaceSnapshot, StoryboardView } from "./CreativeProtocol";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import type { ArtefactRef, Page, TargetRef, WorkspaceRef } from "./SargaProtocol";
import { presentationResource } from "./CreativeProtocol";
import { VsCodePresentationView } from "./VsCodePresentationView";
import { VsCodeStoryboardWorkspace } from "./VsCodeStoryboardWorkspace";

interface Timeline {
    readonly timelineDigest: string;
    readonly range: { readonly start: number; readonly endExclusive: number };
}

interface ExportSelection {
    readonly timing: PresentationTimingSelection;
    readonly timelineDigest: string;
    readonly selectedRange: Timeline["range"];
    readonly destination: string;
    readonly encoding: {
        readonly container: "mp4" | "webm"; readonly videoCodec: "av1" | "vp9";
        readonly width: number; readonly height: number; readonly rateNumerator: number; readonly rateDenominator: number;
        readonly audioCodec: "aac" | "opus"; readonly audioSampleRate: number;
    };
}

interface ExportPlan {
    readonly planId: string;
    readonly planRevision: string;
    readonly inputDigest: string;
    readonly destination: string;
    readonly previousOutputDigest?: string;
    readonly selection: ExportSelection;
}

type StoryboardChoice = { label: string; detail?: string } & (
    { route: "view"; entryId?: string; playback?: boolean } |
    { route: "export" } |
    { route: "receipt"; receipt: PresentationReceiptRef }
);

/** Shows the Presentation workspace catalogue and submits reviewed actions to the shared server. */
export class VsCodePresentationGallery {
    private readonly galleries = new Map<string, VsCodeStoryboardWorkspace>();
    private readonly leases: VsCodePresentationView;

    constructor(private readonly requests: Pick<SargaRequests, "read" | "run">, private readonly views: ReadOnlyViews,
        private readonly ensure?: (root: string) => Promise<void>) {
        this.leases = new VsCodePresentationView(requests, views);
    }

    async workspace(root: string, project?: string): Promise<PresentationWorkspaceSnapshot | undefined> {
        await this.ensure?.(root);
        try {
            return await this.requests.read<PresentationWorkspaceSnapshot>("sarga/project/openPresentation", { root, project });
        } catch (failure) {
            if (failure instanceof Error && failure.message.startsWith("PRESENTATION_PROJECT_UNAVAILABLE:")) return undefined;
            throw failure;
        }
    }

    async browse(workspace: WorkspaceRef, run: boolean, source: string | undefined,
        openNative: (ref: ArtefactRef) => Promise<void>, selectTarget: () => Promise<TargetRef | undefined>): Promise<void> {
        if (run || source) {
            await this.ensure?.(workspace.root);
            return this.browseBoards(workspace, run, source, openNative, selectTarget);
        }
        return this.openGallery(workspace.root, async () => {
            await this.ensure?.(workspace.root);
            return workspace;
        });
    }

    async openWorkspace(root: vscode.Uri): Promise<void> {
        return this.openGallery(root.toString(), async () => {
            const selected = await this.workspace(root.toString());
            if (!selected) throw new Error("The selected workspace has no Presentation catalogue.");
            void vscode.commands.executeCommand("sarga.revealStoryboardSection", selected.workspace.root).then(undefined, () => undefined);
            return selected.workspace;
        });
    }

    private player(root: string): VsCodeStoryboardWorkspace {
        const open = this.galleries.get(root);
        if (open) return open;
        let disabledCenteredLayout = false;
        const player = new VsCodeStoryboardWorkspace(this.views, lease => this.leases.release(lease), async on => {
            if (on) {
                await vscode.commands.executeCommand("workbench.action.toggleZenMode");
                try {
                    if (vscode.workspace.getConfiguration("zenMode").get("centerLayout", true)) {
                        await vscode.commands.executeCommand("workbench.action.toggleCenteredLayout");
                        disabledCenteredLayout = true;
                    }
                } catch (failure) {
                    await vscode.commands.executeCommand("workbench.action.exitZenMode");
                    throw failure;
                }
                return;
            }
            try {
                if (disabledCenteredLayout) await vscode.commands.executeCommand("workbench.action.toggleCenteredLayout");
            } finally {
                disabledCenteredLayout = false;
                await vscode.commands.executeCommand("workbench.action.exitZenMode");
            }
        }, failure => {
            void vscode.window.showErrorMessage(failure instanceof Error ? failure.message : String(failure));
        });
        this.galleries.set(root, player);
        player.panel.onDidDispose(() => {
            if (this.galleries.get(root) === player) this.galleries.delete(root);
        });
        return player;
    }

    private async openGallery(root: string, workspace: () => Promise<WorkspaceRef>): Promise<void> {
        const key = resolve(vscode.Uri.parse(root).fsPath);
        const player = this.player(key);
        player.panel.reveal();
        if (player.catalogueLoading || player.catalogueLoaded) return;
        player.catalogueLoading = true;
        player.catalogueStatus("<p role='status'>Loading storyboards…</p>");
        const active = () => this.galleries.get(key) === player;
        try {
            const selected = await workspace();
            if (!active()) return;
            await this.catalogue(selected, undefined, (rows, more) => {
                if (!active()) return false;
                const count = more ? `${rows.length} boards loaded · Loading…` : `${rows.length} boards`;
                const prompt = rows.length ? "Select a storyboard in the Sarga sidebar." : "No storyboards match this project.";
                player.catalogueStatus(`<p role="status">${count}</p>${more ? "" : `<p>${prompt}</p>`}`);
                return true;
            });
            player.catalogueLoaded = true;
        } catch (failure) {
            if (!active()) return;
            player.catalogueStatus(`<p role="alert">${escapeHtml(failure instanceof Error ? failure.message : String(failure))}</p>`);
            throw failure;
        } finally {
            player.catalogueLoading = false;
        }
    }

    private async browseBoards(workspace: WorkspaceRef, run: boolean, source: string | undefined,
        openNative: (ref: ArtefactRef) => Promise<void>, selectTarget: () => Promise<TargetRef | undefined>): Promise<void> {
        const catalogue = await this.catalogue(workspace);
        const boards = source ? catalogue.filter(board => sameDocument(source, board.board.uri)) : catalogue;

        if (source && boards.length === 1) {
            await this.open(boards[0].presentationBoard!, run, openNative, selectTarget);
            return;
        }
        const entries = this.cards(boards);
        this.views.presentationPanel("Sarga storyboards", entries.html, entries.origins, false);
        if (!entries.choices.length) return;
        const chosen = await vscode.window.showQuickPick(entries.choices, { title: "Open storyboard", ignoreFocusOut: true });
        if (chosen) await this.open(chosen.ref, run, openNative, selectTarget);
    }

    async catalogue(workspace: WorkspaceRef, token?: vscode.CancellationToken,
        showPage?: (boards: StoryboardView[], more: boolean) => boolean): Promise<StoryboardView[]> {
        const boards: StoryboardView[] = [];
        const seen = new Set<string>();
        const ids = new Set<string>();
        let cursor: string | undefined;
        let revision: string | undefined;
        do {
            const page = await this.requests.read<Page<StoryboardView>>("sarga/storyboards/project", { workspace, cursor }, token);
            revision ??= page.revision;
            if (page.revision !== revision || (page.next && seen.has(page.next))) {
                throw new Error("The Presentation catalogue changed. Open the selection again.");
            }
            if (page.next) seen.add(page.next);
            cursor = page.next;
            for (const board of page.items) {
                const ref = board.presentationBoard;
                if (!ref || ids.has(ref.boardId) || ref.session.workspace.id !== workspace.id ||
                    ref.session.workspace.root !== workspace.root || ref.session.workspace.revision !== workspace.revision) {
                    throw new Error("Presentation returned an inconsistent board identity.");
                }
                ids.add(ref.boardId);
                boards.push(board);
            }
            if (showPage && !showPage(boards, !!cursor)) return boards;
        } while (cursor);

        return boards;
    }

    async openPlayer(ref: PresentationBoardRef, project = ref.session.workspace.root): Promise<void> {
        const player = this.player(resolve(vscode.Uri.parse(project).fsPath));
        const generation = player.begin();
        try {
            const board = await this.requests.read<StoryboardView>("sarga/storyboards/board", ref);
            const exact = board.presentationBoard;
            if (!exact || !matchesBoard(ref, exact)) {
                throw new Error("Presentation returned a different storyboard selection.");
            }
            if (!board.presentationTiming) {
                player.replace(generation, this.leases.panels(board, ref.entryId ?? undefined));
                return;
            }
            const lease = await this.requests.read<PresentationViewRef>("sarga/storyboards/presentation", {
                board: exact, entryId: ref.entryId, playback: true,
            });
            try {
                const expected = { ...exact, entryId: undefined, entryRevision: undefined };
                if (!matchesBoard(expected, lease.board) || (lease.playback && !matchesBoard(lease.board, lease.playback.ref.board))) {
                    throw new Error("Presentation returned a playback view for a different storyboard.");
                }
                player.replace(generation, this.leases.playback(board.title, lease));
            } catch (failure) {
                if (lease.playback) this.leases.release(lease.playback);
                throw failure;
            }
        } catch (failure) {
            player.replace(generation, { html: `<p role="alert">${escapeHtml(failure instanceof Error ? failure.message : String(failure))}</p>` });
        }
    }

    private cards(boards: StoryboardView[]) {
        const choices = boards.map(item => ({
            label: item.title,
            detail: item.presentationBoard!.boardId,
            uri: item.thumbnail && presentationResource(item.thumbnail.uri),
            ref: item.presentationBoard!,
        }));
        const cards = choices.map(item => `<article><h2>${escapeHtml(item.label)}</h2>` +
            (item.uri ? `<img alt="${escapeHtml(item.label)}" src="${escapeHtml(item.uri.href)}">` : "") +
            `<p>${escapeHtml(item.detail)}</p></article>`).join("");
        return {
            choices, html: cards || "<p>No storyboards match this workspace selection.</p>",
            origins: choices.flatMap(row => row.uri ? [row.uri.origin] : []),
        };
    }

    async open(ref: PresentationBoardRef, run: boolean, openNative: (ref: ArtefactRef) => Promise<void>,
        selectTarget: () => Promise<TargetRef | undefined>): Promise<void> {
        const board = await this.requests.read<StoryboardView>("sarga/storyboards/board", ref);
        const exact = board.presentationBoard;
        if (!exact || exact.boardId !== ref.boardId || exact.session.hostGeneration !== ref.session.hostGeneration) {
            throw new Error("Presentation returned a different storyboard selection.");
        }
        if (run) return this.export(board);
        const choices: StoryboardChoice[] = [
            ...(board.thumbnail ? [{ label: "Open cover", route: "view" as const }] : []),
            ...(board.presentationTiming ? [
                { label: "Play storyboard", route: "view" as const, playback: true },
                { label: "Export animatic", route: "export" as const },
            ] : []),
            ...board.shots.flatMap(shot => [
                ...(shot.media.length ? [{ label: shot.title, detail: "Open panel image", route: "view" as const, entryId: shot.id }] : []),
                ...(board.presentationTiming ? [{ label: shot.title, detail: "Play from this entry", route: "view" as const,
                    entryId: shot.id, playback: true }] : []),
            ]),
            ...(board.presentationPreviews ?? []).map(({ receipt, entryId }) => ({
                label: entryId ? `Open saved output · ${entryId}` : "Open saved output",
                detail: receipt.ownerKind === "SDK" ? "Sarga SDK receipt" : "Presentation receipt",
                route: "receipt" as const, receipt,
            })),
        ];
        if (!choices.length) {
            await this.views.open(board.title, [exact.boardId, ...board.shots.map(shot => shot.title)].join("\n"));
            return;
        }
        const chosen = await vscode.window.showQuickPick(choices, { title: board.title, ignoreFocusOut: true });
        if (!chosen) return;
        if (chosen.route === "export") return this.export(board);
        if (chosen.route === "receipt") {
            const target = chosen.receipt.ownerKind === "SDK" ? await selectTarget() : undefined;
            if (chosen.receipt.ownerKind === "SDK" && !target) return;
            return this.reopen(exact.session.workspace, chosen.receipt, target, openNative);
        }
        const lease = await this.requests.read<PresentationViewRef>("sarga/storyboards/presentation", {
            board: exact, entryId: chosen.entryId, playback: chosen.playback ?? false,
        });
        await this.leases.open(board.title, exact.session.workspace, lease);
    }

    private async export(board: StoryboardView): Promise<void> {
        const timing = board.presentationTiming;
        if (!timing) throw new Error("This storyboard has no timed animatic export.");
        const timeline = await this.requests.read<Timeline>("sarga/storyboards/timeline", { selection: timing });
        const format = await vscode.window.showQuickPick([
            { label: "MP4 · AV1 / AAC", container: "mp4" as const, videoCodec: "av1" as const, audioCodec: "aac" as const },
            { label: "WebM · VP9 / Opus", container: "webm" as const, videoCodec: "vp9" as const, audioCodec: "opus" as const },
        ], { title: "Animatic format" });
        if (!format) return;
        const destination = await vscode.window.showInputBox({
            title: "Animatic destination",
            value: `build/presentation/animatics/${timing.board.boardId}.${format.container}`,
            ignoreFocusOut: true,
        });
        if (!destination) return;
        const selection: ExportSelection = {
            timing, destination, selectedRange: timeline.range, timelineDigest: timeline.timelineDigest,
            encoding: {
                container: format.container, videoCodec: format.videoCodec, audioCodec: format.audioCodec,
                width: 1920, height: 1080, rateNumerator: 24, rateDenominator: 1, audioSampleRate: 48_000,
            },
        };
        const plan = await this.requests.read<ExportPlan>("sarga/storyboards/exportPlan", selection);
        const workspace = timing.board.session.workspace;
        const detail = [
            board.title, plan.destination, format.label, "1920 × 1080 · 24 fps",
            `Ticks ${selection.selectedRange.start}–${selection.selectedRange.endExclusive}`,
            ...(plan.previousOutputDigest ? [`Replace output ${plan.previousOutputDigest}`] : []),
        ].join("\n");
        const grant = await reviewGrant(workspace, "export-animatic", plan.planRevision, "Export this animatic?", detail);
        if (!grant) return;
        const receipt = await this.requests.run<PresentationReceiptRef>("sarga/storyboards/export", { plan, grant }, "Exporting animatic");
        if (receipt.ownerKind !== "PRESENTATION") throw new Error("The animatic receipt has a different issuer.");
        await this.reopen(workspace, receipt, undefined, async () => {});
    }

    private async reopen(workspace: WorkspaceRef, ref: PresentationReceiptRef, target: TargetRef | undefined,
        openNative: (ref: ArtefactRef) => Promise<void>): Promise<void> {
        const output = await this.requests.read<PresentationReceiptOutput>("sarga/storyboards/receipt", { workspace, ref, target });
        if (output.artefact) return openNative(output.artefact);
        if (!output.view || output.view.availability !== "current" || !output.view.viewUri) {
            throw new Error(`The Presentation export is ${output.view?.availability ?? "unavailable"}.`);
        }
        this.leases.openVideo("Sarga animatic", output.view.viewUri);
    }
}

function sameDocument(left: string, right: string): boolean {
    const a = vscode.Uri.parse(left);
    const b = vscode.Uri.parse(right);
    return a.scheme === "file" && b.scheme === "file" && a.fsPath === b.fsPath;
}

function matchesBoard(selected: PresentationBoardRef, actual: PresentationBoardRef): boolean {
    return isDeepStrictEqual(selected.session, actual.session) &&
        selected.boardId === actual.boardId && selected.catalogueRevision === actual.catalogueRevision &&
        (selected.entryId ?? undefined) === (actual.entryId ?? undefined) &&
        (selected.boardRevision ?? actual.boardRevision) === actual.boardRevision &&
        (selected.sourceDigest ?? actual.sourceDigest) === actual.sourceDigest &&
        (selected.entryRevision ?? actual.entryRevision) === actual.entryRevision;
}
