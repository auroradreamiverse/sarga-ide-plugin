import { strict as assert } from "node:assert";
import { createHash } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";
import * as vscode from "vscode";
import type {
    ArtefactView, AssetRecipe, AssetView, MediaHandoffPlan, MediaRenderChoice, MediaRequest, MediaView,
    PipelineEntry, PipelineGraph, PipelineRun, RenderResult, SavedStoryboardPreview, StoryboardView,
} from "../src/CreativeProtocol";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import type { ArtefactRef, ArtefactSummary, Diagnostic, Page, TargetRef } from "../src/SargaProtocol";
import { VsCodeCreativeViews } from "../src/VsCodeCreativeViews";
import { sdkReviews, type ReviewReply } from "./SdkReviewFixture";
import { assertDialog, assertInputValidation, assertWebview, chooseDialogButton, chooseQuickPickItem, dismissQuickInput, fillInputBox } from "./WorkbenchSelection";
import type { ActionContextSelection, ContextualActionCandidate } from "../src/ActionContextProtocol";
import { playbackFrameRequest, playbackTimeline } from "../src/StoryboardPlayback";

const framePng = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGMQaFgAAAHUATFEKli4AAAAAElFTkSuQmCC";

export async function verifyCreativeReviews(root: vscode.Uri, portFile: string, extension: vscode.Uri): Promise<void> {
    const target: TargetRef = {
        workspace: { id: "course-creative", root: root.toString(), revision: 1 },
        module: ":", target: "course", sdk: "sarga", graphFingerprint: "course-creative-graph-1", dialect: "KOTLIN",
    };
    const mesh = receipt(target, "beacon-mesh.fbx", "sarga.interchange.fbx", "beacon-mesh");
    const content = receipt(target, "beacon-content.json", "sarga.unreal.content", "beacon-content");
    await verifyArtefactProjection(target, portFile, content);
    await verifyPipeline(target, portFile, mesh, content);
    await verifyPipelineDefinition(target, portFile);
    await verifyAsset(target, portFile, mesh, content);
    await verifyStoryboard(target, portFile);
    await verifyStoryboardPlayback(target, portFile, extension);
    await verifyStoryboardSavedVariants(target, portFile, extension);
    await verifyMedia(target, portFile);
    await verifyCancelledTargetSelection(target);
}

async function verifyStoryboardSavedVariants(target: TargetRef, port: string, extension: vscode.Uri) {
    const ref = receipt(target, "arrival-variants.json", "sdk-storyboard", "arrival-variants");
    const sheet = { ...receipt(target, "arrival-contact-sheet.png", "png", "arrival-sheet"), receiptId: undefined };
    const audio = { ...receipt(target, "arrival-practice.wav", "audio/wav", "arrival-practice"), receiptId: undefined };
    const clip = receipt(target, "arrival-directors-cut", "unreal.storyboard.media", "arrival-director");
    const remote = { ...sheet, uri: "file://untrusted-host/share/arrival-contact-sheet.png" };
    const stale = receipt(target, "arrival-older.wav", "audio/wav", "arrival-older");
    const title = "Arrival saved variants";
    const pin = (source: ArtefactRef): SavedStoryboardPreview => ({
        boardId: ref.receiptId!, boardRevision: ref.identity, entryId: ref.receiptId!, availability: "current",
        profileId: "unreal-editor", profileRevision: "qualified", operationId: "arrival-preview",
        actionRevision: "arrival-action-1", sourceRefs: [ref.uri],
        content: { uri: source.uri, receiptId: source.receiptId, digest: source.identity, format: source.format },
    });
    const board: StoryboardView = { board: ref, revision: ref.identity, title, groups: [], shots: [],
        outputs: [clip, audio, sheet, remote, stale], diagnostics: [],
        savedPreviews: [pin(clip), pin(audio), pin(sheet), pin(remote), { ...pin(stale), boardRevision: "previous-board" }] };
    const unavailable: MediaView = { source: clip, kind: "media", capabilities: { revision: "media-1", available: [], unavailable: {} },
        metadata: { mediaAvailability: "unavailable" }, diagnostics: [{ severity: "warning", code: "MISSING_RENDER",
            message: "The selected Unreal render is offline." }], settings: {}, variants: [] };
    const open = { method: "sarga/storyboards/open", input: ref, result: board };
    const preview = { method: "sarga/media/preview", input: { target, source: clip } };
    const sheetUri = vscode.Uri.parse(sheet.uri);
    const audioUri = vscode.Uri.parse(audio.uri);
    await vscode.workspace.fs.writeFile(sheetUri, Buffer.from(framePng, "base64"));
    await vscode.workspace.fs.writeFile(audioUri, arrivalAudio());
    try {
        await withReviews(target, [
            open, open, { ...preview, result: unavailable },
            open, { ...preview, result: { ...unavailable, source: { ...clip, identity: "other-cinematic-receipt" } } },
            { ...open, result: { ...board, outputs: [audio, sheet], savedPreviews: [pin(audio), pin(sheet)] } },
            { ...open, result: { ...board, outputs: [stale], savedPreviews: [{ ...pin(stale), availability: "stale" }] } },
        ], async creative => {
            const handlers = new Map(creative.contextualHandlers(async () => {}));
            const invoke = async () => handlers.get("storyboard.saved-media")!({
                selection: { subject: { evidence: { storyboard: { board: ref } } } }, scope: {},
                action: { id: "storyboard.saved-media", label: "Saved storyboard media", candidates: [] },
                candidate: { label: title, evidence: { ref }, target, requiresGradlePreparation: false },
            });
            const cancelled = invoke();
            await dismissQuickInput(port, "Saved storyboard media");
            await cancelled;
            const archived = invoke();
            await chooseQuickPickItem(port, "Saved storyboard media", clip.receiptId!);
            await archived;
            await assertWebview(port, title, `
                document.querySelector('[role=status]')?.textContent === 'The selected Unreal render is offline.' &&
                document.querySelectorAll('[aria-label="Saved storyboard sheets"] img').length === 1 &&
                document.querySelector('[aria-label="Saved storyboard sheets"] img')?.alt === 'arrival-contact-sheet.png' &&
                !document.body.textContent.includes('arrival-older') && !document.querySelector('[data-play]')
            `);
            const inconsistent = invoke();
            await chooseQuickPickItem(port, "Saved storyboard media", clip.receiptId!);
            await inconsistent;
            await assertWebview(port, title, "document.querySelector('[role=status]')?.textContent === 'Sarga returned a different media source.'");
            await invoke();
            await assertWebview(port, title, `
                document.querySelector('audio')?.getAttribute('src')?.endsWith('/arrival-practice.wav') &&
                document.querySelector('[data-seek]')?.max === '2' && !document.querySelector('[data-seek]')?.disabled
            `);
            await invoke();
            await assertWebview(port, title, `
                document.querySelector('[role=status]')?.textContent.includes('No current playable media') &&
                !document.querySelector('audio, [data-play], [aria-label="Saved storyboard sheets"]')
            `);
        }, extension);
    } finally {
        await vscode.workspace.fs.delete(audioUri);
        await vscode.workspace.fs.delete(sheetUri);
    }

    const frameClock = { timelineId: "arrival-clock", unit: "frames", numerator: 1, denominator: 24 };
    const valid = [{ unit: "frames", start: 4, endExclusive: 6 }, { unit: "frames", start: 6, endExclusive: 8 }];
    const timeline = playbackTimeline(frameClock, valid);
    assert.ok(timeline);
    assert.equal(timeline.start, 4);
    assert.equal(timeline.endExclusive, 8);
    for (const clock of [undefined, { ...frameClock, unit: "seconds" }, { ...frameClock, numerator: 0 },
        { ...frameClock, numerator: 0.5 }, { ...frameClock, denominator: NaN }]) {
        assert.equal(playbackTimeline(clock, valid), undefined);
    }
    for (const ranges of [undefined, [], [{ unit: "seconds", start: 4, endExclusive: 6 }],
        [{ unit: "frames", start: 4.5, endExclusive: 6 }], [{ unit: "frames", start: 4, endExclusive: 6.5 }],
        [{ unit: "frames", start: Number.MIN_SAFE_INTEGER, endExclusive: Number.MAX_SAFE_INTEGER }]]) {
        assert.equal(playbackTimeline(frameClock, ranges), undefined);
    }
    const accepted = { type: "storyboard.frame.open", request: 9, frame: 6 };
    assert.deepEqual(playbackFrameRequest(accepted, timeline), accepted);
    for (const invalid of [null, 1, { ...accepted, type: "storyboard.frame.result" }, { ...accepted, request: "9" },
        { ...accepted, request: 1.5 }, { ...accepted, frame: "6" }, { ...accepted, frame: 6.5 }, { ...accepted, frame: 8 }]) {
        assert.equal(playbackFrameRequest(invalid, timeline), undefined);
    }
}

async function verifyStoryboardPlayback(target: TargetRef, portFile: string, extension: vscode.Uri): Promise<void> {
    const root = vscode.Uri.parse(target.workspace.root);
    const bundle = receipt(target, "arrival-saved-animatic", "unreal.storyboard.media", "arrival-animatic");
    const clip = receipt(target, "arrival-audio.wav", "wav", "arrival-score");
    const mediaRoot = vscode.Uri.parse(bundle.uri);
    const frame8 = { ...receipt(target, "arrival-saved-animatic/frame_00000000.png", "png", "8"), receiptId: undefined };
    const frame11 = { ...receipt(target, "arrival-saved-animatic/frame_00000003.png", "png", "11"), receiptId: undefined };
    const ref = receipt(target, "arrival-playback.json", "sdk-storyboard", "arrival-playback");
    const revision = ref.identity;
    const timebase = { timelineId: "arrival-clock", unit: "frames", numerator: 1, denominator: 24 };
    const availableRanges = [{ unit: "frames", start: 8, endExclusive: 9 }, { unit: "frames", start: 11, endExclusive: 12 }];
    const timeline = playbackTimeline(timebase, [...availableRanges].reverse());
    assert.ok(timeline);
    assert.deepEqual(timeline.available.map(range => range.start), [8, 11]);
    assert.equal(playbackTimeline(timebase, [...availableRanges, availableRanges[0]]), undefined);
    assert.equal(playbackFrameRequest({ type: "storyboard.frame.open", request: 1, frame: 9 }, timeline), undefined);
    assert.equal(playbackFrameRequest({ type: "storyboard.frame.open", request: -1, frame: 8 }, timeline), undefined);

    const selection = (source: ArtefactRef, shotId?: string) => ({
        boardId: ref.receiptId!, boardRevision: revision, entryId: shotId ?? ref.receiptId!, shotId,
        content: { uri: source.uri, digest: source.identity, receiptId: source.receiptId, format: source.format },
        sourceRefs: [ref.uri], availability: "current", actionRevision: "arrival-review",
        profileId: "unreal-editor", profileRevision: "recorded-unreal-editor", operationId: "arrival-production",
    });
    const board: StoryboardView = {
        board: ref, revision, title: "Arrival audio board", outputs: [clip], diagnostics: [],
        timing: { clock: { ticksPerSecond: 24, originTick: 0 } },
        savedPreviews: [selection(clip)], groups: [{ id: "scene", title: "Arrival stage", entries: ["arrival", "beacon"] }],
        shots: [{ id: "arrival", title: "Arrival animatic", annotations: [], cues: [], media: [bundle],
            savedPreviews: [{ ...selection(bundle, "arrival"), timebase, ranges: availableRanges }],
            resolvedRange: { start: 8, endExclusive: 12 }, resolvedCues: [{ cueId: "arrival-score", trackId: "music", tick: 8 }] },
        { id: "beacon", title: "Beacon panel", annotations: [], cues: [], media: [] }],
    };
    const base = (source: ArtefactRef): MediaView => ({
        source, kind: "media", capabilities: { available: [], unavailable: {}, revision },
        metadata: {}, settings: {}, variants: [], diagnostics: [],
    });
    const frameView = { ...base(bundle), metadata: { pass: "main", mediaAvailability: "available" },
        profile: "unreal-editor", timebase, availableRanges };
    const open = { method: "sarga/storyboards/open", input: ref, result: board };
    const read = { method: "sarga/media/preview", input: { target, source: bundle }, result: frameView };
    const frame = (number: number, preview: ArtefactRef) => ({
        ...read, input: { ...read.input, profile: "unreal-editor", variant: "main", firstFrame: number, lastFrame: number },
        result: { ...frameView, resource: preview.uri, preview },
    });

    await vscode.workspace.fs.createDirectory(mediaRoot);
    await vscode.workspace.fs.writeFile(vscode.Uri.parse(frame8.uri), Buffer.from(framePng, "base64"));
    await vscode.workspace.fs.writeFile(vscode.Uri.parse(frame11.uri), Buffer.from(framePng, "base64"));
    await vscode.workspace.fs.writeFile(vscode.Uri.parse(clip.uri), arrivalAudio());
    try {
        await withReviews(target, [open, read, frame(8, frame8), frame(11, frame11), frame(8, frame8), open,
            open, { ...read, input: { target, source: clip }, result: { ...base(clip), resource: clip.uri, preview: clip } },
        ], async creative => {
            const handlers = new Map(creative.contextualHandlers(async () => {}));
            const invoke = async (id: string, shotId?: string) => handlers.get(id)!({
                selection: { subject: { evidence: { storyboard: { board: ref, shotId } } } }, scope: {},
                action: { id, label: id, candidates: [] },
                candidate: { label: board.title, target, requiresGradlePreparation: false, evidence: { ref, shotId } },
            });
            const title = board.shots[0].title;
            await invoke("storyboard.timeline", "arrival");
            await assertWebview(portFile, title, `
                document.querySelector('[data-frame]')?.naturalWidth > 0 &&
                document.querySelector('[data-timecode]')?.value === '00:00:00.333 · frame 8' &&
                document.querySelector('[aria-label="Missing frames"]')?.textContent.includes('Frames 9–10 unavailable') &&
                document.querySelector('[aria-label="Storyboard tracks"]')?.textContent.includes('music') &&
                document.querySelector('meta[http-equiv="Content-Security-Policy"]')?.content.includes("default-src 'none'") &&
                !!document.querySelector('script[src$="/storyboard-player.js"]')?.nonce &&
                !!getComputedStyle(document.body).getPropertyValue('--vscode-editor-background').trim()
            `);
            const seek = (value: number) => `(() => {
                const seek = document.querySelector('[data-seek]');
                if (!seek || seek.disabled) return false;
                seek.value = '${value}';
                seek.dispatchEvent(new Event('input'));
                return true;
            })()`;
            await assertWebview(portFile, title, seek(9));
            await assertWebview(portFile, title, `document.querySelector('[data-status]')?.textContent === 'Frame 9 is unavailable.'`);
            await assertWebview(portFile, title, seek(11));
            await assertWebview(portFile, title, `document.querySelector('[data-frame]')?.alt === 'Frame 11'`);
            await assertWebview(portFile, title, `(() => {
                const play = document.querySelector('[data-play]');
                if (!play) return false;
                play.click();
                if (play.textContent !== 'Pause') return false;
                play.click();
                return play.textContent === 'Play';
            })()`);
            await assertWebview(portFile, title, `document.querySelector('[data-frame]')?.alt === 'Frame 8'`);

            await invoke("storyboard.timeline", "beacon");
            await assertWebview(portFile, "Beacon panel", `!!document.querySelector('article') && !document.querySelector('[data-play]')`);
            const audio = invoke("storyboard.saved-media");
            await chooseQuickPickItem(portFile, "Saved storyboard media", board.title);
            await audio;
            await assertWebview(portFile, board.title, `!!document.querySelector('audio') &&
                document.querySelector('[aria-label="Storyboard entries"] a')?.getAttribute('href') === '#shot-0' &&
                document.querySelector('[aria-label="Storyboard tracks"]')?.textContent.includes('audio') &&
                document.querySelector('[data-seek]')?.disabled === false`);
            await assertWebview(portFile, board.title, seek(1));
            await assertWebview(portFile, board.title, `document.querySelector('[data-timecode]')?.value === '00:00:01.000'`);
        }, extension);
    } finally {
        await vscode.workspace.fs.delete(vscode.Uri.joinPath(root, "arrival-audio.wav"));
        await vscode.workspace.fs.delete(mediaRoot, { recursive: true });
    }
}

function arrivalAudio(): Buffer {
    const rate = 8000;
    const sampleCount = 2 * rate;
    const audio = Buffer.alloc(44 + 2 * sampleCount);
    audio.write("RIFF", 0);
    audio.writeUInt32LE(audio.length - 8, 4);
    audio.write("WAVEfmt ", 8);
    audio.writeUInt32LE(16, 16);
    audio.writeUInt16LE(1, 20);
    audio.writeUInt16LE(1, 22);
    audio.writeUInt32LE(rate, 24);
    audio.writeUInt32LE(2 * rate, 28);
    audio.writeUInt16LE(2, 32);
    audio.writeUInt16LE(16, 34);
    audio.write("data", 36);
    audio.writeUInt32LE(2 * sampleCount, 40);
    for (let sample = 0; sample < sampleCount; sample++) {
        audio.writeInt16LE(Math.floor(2048 * Math.sin(2 * Math.PI * 440 * sample / rate)), 44 + 2 * sample);
    }
    return audio;
}

async function verifyPipelineDefinition(target: TargetRef, portFile: string): Promise<void> {
    const root = vscode.Uri.parse(target.workspace.root);
    const sourceFile = vscode.Uri.joinPath(root, "beacon-preview.yaml");
    const output = vscode.Uri.joinPath(root, "beacon-preview-converted.sarga");
    const text = "name: Beacon Preview\nstages: []\n";
    const source = { uri: sourceFile.toString(), contentDigest: createHash("sha256").update(text).digest("hex") };
    const query = { workspace: target.workspace, source };
    const conversion = { ...query, output: output.toString(), format: "SARGA" };
    const review = { selection: conversion, sdk: "sarga", approvalFingerprint: "beacon-preview-approval" };
    const converted = { ...receipt(target, "beacon-preview-converted.sarga", "sarga", "beacon-preview"), target: undefined };
    const prepare = { method: "sarga/pipelines/previewConversion", input: conversion, result: review };
    await withReviews(target, [
        { method: "sarga/pipelines/inspectSource", input: query, result: { ...query, text } },
        { method: "sarga/pipelines/validateSource", input: query, result: [] },
        prepare,
        prepare,
        { method: "sarga/pipelines/convertSource", input: { selection: review }, result: converted,
            grantAction: "pipeline.convert", grantFingerprint: review.approvalFingerprint },
        prepare,
    ], async creative => {
        const handlers = new Map(creative.contextualHandlers(async () => {}));
        const invoke = (id: string) => handlers.get(id)!({
            selection: { subject: { workflow: { pipelineSource: source } } }, scope: {},
            action: { id, label: id, candidates: [] },
            candidate: { label: "Beacon Preview", requiresGradlePreparation: false,
                workflow: { pipelineSource: source, pipelineWorkspace: target.workspace,
                    pipelineFormat: "SARGA", artefacts: [], logUris: [] } },
        });
        await invoke("pipeline.open-definition");
        await expectEvidence("name: Beacon Preview");
        await invoke("pipeline.validate");
        await expectEvidence(source.uri, "Definition valid.");
        const refused = invoke("pipeline.convert");
        await fillInputBox(portFile, "Converted pipeline path", sourceFile.fsPath);
        await assertInputValidation(portFile, "Converted pipeline path", "Choose an absolute path distinct from the source.");
        await enter(portFile, "Converted pipeline path", output.fsPath);
        await chooseDialogButton(portFile, "Convert this saved pipeline definition?", "Cancel");
        await refused;
        const approved = invoke("pipeline.convert");
        await enter(portFile, "Converted pipeline path", output.fsPath);
        await chooseDialogButton(portFile, "Convert this saved pipeline definition?", "Approve");
        await approved;
        await expectEvidence(output.toString(), converted.identity);

        const existing = Buffer.from("Existing reviewed definition\n");
        await vscode.workspace.fs.writeFile(output, existing);
        try {
            const replace = invoke("pipeline.convert");
            await enter(portFile, "Converted pipeline path", output.fsPath);
            await chooseDialogButton(portFile, "Replace the existing pipeline output?", "Cancel");
            await replace;
            assert.deepEqual(Buffer.from(await vscode.workspace.fs.readFile(output)), existing);
        } finally {
            await vscode.workspace.fs.delete(output);
        }
    });
    const invalid: Diagnostic = { code: "PIPELINE_SYNTAX", severity: "error", message: "Stage 'preview' has no task" };
    const directory = vscode.Uri.joinPath(root, "beacon-preview-directory");
    await vscode.workspace.fs.createDirectory(directory);
    try {
        await withReviews(target, [
            { method: "sarga/pipelines/validateSource", input: query, result: [invalid] },
            { method: "sarga/pipelines/validateSource", input: query, result: undefined, failure: new Error("SDK validation unavailable") },
            { ...prepare, result: { ...review, selection: { ...conversion, output: sourceFile.toString() } } },
            prepare,
        ], async creative => {
            const handlers = new Map(creative.contextualHandlers(async () => {}));
            const invoke = async (id: string, format: "SARGA" | null = "SARGA") => handlers.get(id)!({
                selection: { subject: { workflow: { pipelineSource: source } } }, scope: {},
                action: { id, label: id, candidates: [] },
                candidate: { label: "Beacon Preview", requiresGradlePreparation: false,
                    workflow: { pipelineSource: source, pipelineWorkspace: target.workspace,
                        pipelineFormat: format ?? undefined, artefacts: [], logUris: [] } },
            });
            await assert.rejects(invoke("pipeline.convert", null), /format offered by the SDK/u);
            await invoke("pipeline.validate");
            await expectEvidence(source.uri, "PIPELINE_SYNTAX: Stage 'preview' has no task");
            await invoke("pipeline.validate");
            await expectEvidence(source.uri, "SDK validation unavailable");
            const building = invoke("pipeline.convert");
            await fillInputBox(portFile, "Converted pipeline path", "relative/path.sarga");
            await assertInputValidation(portFile, "Converted pipeline path", "Choose an absolute path distinct from the source.");
            await dismissQuickInput(portFile, "Converted pipeline path");
            await building;
            const folder = assert.rejects(invoke("pipeline.convert"), /Choose a local file/u);
            await enter(portFile, "Converted pipeline path", directory.fsPath);
            await folder;
            const wrong = assert.rejects(invoke("pipeline.convert"), /review for another conversion/u);
            await enter(portFile, "Converted pipeline path", output.fsPath);
            await wrong;
            const stale = assert.rejects(invoke("pipeline.convert"), /destination changed during review/u);
            await enter(portFile, "Converted pipeline path", output.fsPath);
            await assertDialog(portFile, "Convert this saved pipeline definition?", "beacon-preview-converted.sarga");
            await vscode.workspace.fs.writeFile(output, Buffer.from("A different process published this file.\n"));
            try {
                await chooseDialogButton(portFile, "Convert this saved pipeline definition?", "Approve");
                await stale;
                assert.equal(Buffer.from(await vscode.workspace.fs.readFile(output)).toString(), "A different process published this file.\n");
            } finally { await vscode.workspace.fs.delete(output); }
        });
    } finally {
        await vscode.workspace.fs.delete(directory, { recursive: true });
    }
}

async function verifyCancelledTargetSelection(target: TargetRef) {
    const discovery = {
        method: "sarga/project/openPresentation",
        input: { root: vscode.workspace.workspaceFolders?.[0]?.uri.toString() },
        result: undefined,
        failure: new Error("PRESENTATION_PROJECT_UNAVAILABLE: no Presentation project"),
    };
    const sdk = sdkReviews(target, [discovery]);
    const views = new ReadOnlyViews();
    const bindings = new VsCodeCreativeViews({
        activeTarget: async () => undefined, workspaceFor: async () => undefined,
    }, sdk.requests, views).bind();
    const existing = vscode.window.tabGroups.all.flatMap(group => group.tabs).map(tab => tab.label);
    try {
        for (const command of ["inspectArtefact", "viewPipeline", "runPipeline", "openStoryboard"]) {
            await vscode.commands.executeCommand(`sarga.${command}`);
        }
        sdk.verify();
        assert.deepEqual(vscode.window.tabGroups.all.flatMap(group => group.tabs).map(tab => tab.label), existing);
    } finally {
        for (const binding of bindings) binding.dispose();
        views.dispose();
    }
}

async function verifyArtefactProjection(target: TargetRef, portFile: string, content: ArtefactRef) {
    const archive = receipt(target, "course.splan", "sarga-plan-archive", "course-plan");
    const source = vscode.Uri.joinPath(vscode.Uri.parse(target.workspace.root), "Beacon.sarga").toString();
    const artefact: ArtefactView = {
        ...opened(archive, "Course plan"),
        entries: [content], sources: [source], dependencyReceiptIds: [sourcePin(content).receiptId],
        metadata: { availability: "current", stageId: "package-course", pipelineRef: ":course-content" },
    };
    const projection = {
        kind: "jvmApi", version: 1, revision: "course-projection-1",
        items: [{ id: "Beacon", kind: "class", provenance: "Course", relatedReceiptId: content.receiptId, digest: content.identity }],
    };
    const first = { ...projection, items: [{ ...projection.items[0], id: "Stale Beacon", digest: "stale-beacon" }], nextCursor: "projection-next" };
    const query = { ref: archive, kind: "jvmApi", version: 1 };
    await withReviews(target, [
        artefacts(target, [{ ref: archive, metadata: artefact.metadata }, { ref: content, metadata: {} }]),
        { method: "sarga/artefacts/open", input: archive, result: artefact },
        { method: "sarga/artefacts/project", input: { ...query, cursor: undefined }, result: { ...artefact, projection: first } },
        { method: "sarga/artefacts/project", input: { ...query, cursor: first.nextCursor }, result: { ...artefact, projection } },
        { method: "sarga/artefacts/open", input: content, result: opened(content, "Resolved Beacon class evidence") },
    ], async () => {
        const command = vscode.commands.executeCommand("sarga.inspectArtefact");
        await Promise.race([
            (async () => {
                await chooseQuickPickItem(portFile, "Saved Sarga artefact", "course.splan");
                await chooseQuickPickItem(portFile, "Inspect saved SDK receipt", "Public JVM API");
            })(),
            Promise.resolve(command).then(() => { throw new Error("The artefact workflow ended before selecting its JVM API projection."); }),
        ]);
        await chooseQuickPickItem(portFile, "SDK projection", "Next page");
        await chooseQuickPickItem(portFile, "SDK projection", "Open Beacon");
        await command;
        await expectEvidence(content.identity, "Resolved Beacon class evidence");
    });

    await withReviews(target, [
        artefacts(target, [{ ref: archive, metadata: artefact.metadata }]),
        { method: "sarga/artefacts/open", input: archive, result: { ...artefact, reconstructed: true, representation: undefined } },
        { method: "sarga/artefacts/open", input: content, result: opened(content, "Related Beacon package") },
        artefacts(target, [{ ref: content, metadata: {} }]),
        { method: "sarga/artefacts/open", input: content, result: { ...opened(content, ""), metadata: { nativeKind: "Unreal package" } } },
        { method: "sarga/artefacts/project", input: { ref: content, kind: "nativeInventory", version: 1, cursor: undefined },
            result: { ...opened(content, ""), diagnostics: [{ code: "NATIVE_INVENTORY_UNAVAILABLE", severity: "warning",
                message: "Open the saved project to inspect its native inventory." }] } },
    ], async () => {
        const related = vscode.commands.executeCommand("sarga.inspectArtefact");
        await chooseQuickPickItem(portFile, "Saved Sarga artefact", "course.splan");
        await chooseQuickPickItem(portFile, "Inspect saved SDK receipt", "Open related package output");
        await chooseQuickPickItem(portFile, "Related package output", "beacon-content.json");
        await related;
        await expectEvidence("Related Beacon package", content.identity);

        const native = vscode.commands.executeCommand("sarga.inspectArtefact");
        await chooseQuickPickItem(portFile, "Saved Sarga artefact", "beacon-content.json");
        await chooseQuickPickItem(portFile, "Inspect saved SDK receipt", "Native inventory");
        await native;
        await expectEvidence("NATIVE_INVENTORY_UNAVAILABLE", content.identity);
    });

    await withReviews(target, [
        artefacts(target, [{ ref: archive, metadata: {} }]),
        artefacts(target, [{ ref: archive, metadata: {} }]),
        { method: "sarga/artefacts/open", input: archive, result: artefact },
    ], async () => {
        const cancel = vscode.commands.executeCommand("sarga.inspectArtefact");
        await dismissQuickInput(portFile, "Saved Sarga artefact");
        await cancel;
        const inspect = vscode.commands.executeCommand("sarga.inspectArtefact");
        await chooseQuickPickItem(portFile, "Saved Sarga artefact", "course.splan");
        await dismissQuickInput(portFile, "Inspect saved SDK receipt");
        await inspect;
        await expectEvidence("Course plan");
    });
}

async function verifyPipeline(target: TargetRef, portFile: string, mesh: ArtefactRef, content: ArtefactRef) {
    const pipeline = receipt(target, "course-content.splan", "sarga-plan-archive", "course-content");
    const entry: PipelineEntry = { id: ":course-content", name: "Course content", runnable: true, revision: "pipeline-1", ref: pipeline };
    const graph: PipelineGraph = {
        pipeline, revision: "course-content-graph-1", inputRevision: "course-inputs-1", resolved: true, profile: "desktop",
        nodes: [
            { id: "export-mesh", label: "Export Beacon", inputTypes: {}, outputTypes: { mesh: mesh.format } },
            { id: "import-beacon", label: "Import Beacon", inputTypes: { asset: mesh.format }, outputTypes: { content: content.format },
                sdkStage: { operation: "sarga.unreal.asset-import", operationVersion: 1, executor: "unreal-editor",
                    tool: "Unreal", profile: "desktop", location: { file: "Beacon.sarga", line: 12 },
                    inputs: [{ id: "asset", type: mesh.format, version: 1, shape: "one",
                        producer: { kind: "stage", identity: "export-mesh", outputId: "mesh" } }],
                    outputs: [{ id: "content", type: content.format, version: 1, shape: "one" }],
                } },
        ],
        handoffs: [{ fromNode: "export-mesh", fromSlot: "mesh", toNode: "import-beacon", toSlot: "asset", contract: mesh.format }],
        dependencies: { "import-beacon": ["export-mesh"] },
        exports: [{ id: "beacon", producer: { kind: "stage", identity: "import-beacon", outputId: "content" }, destination: "desktop" }],
        diagnostics: [],
    };
    const currentInput = { ref: mesh, metadata: { availability: "current", pipelineRef: entry.id,
        workflowGraphRevision: graph.revision, stageId: "export-mesh", workflowOutputId: "mesh", formatVersion: "1" } };
    const staleInput = { ref: { ...mesh, receiptId: "stale-beacon" }, metadata: { ...currentInput.metadata, availability: "stale" } };
    const run: PipelineRun = {
        states: { "import-beacon": "completed" }, evidence: [content], stageReceipts: { "import-beacon": [content] },
        receiptLineage: [{ stageId: "import-beacon", outputId: "content", receipt: content, dependencyReceiptIds: [sourcePin(mesh).receiptId] }],
        diagnostics: [],
    };
    const graphSelection = { target, pipeline, registration: entry, inputs: [] };
    const pinnedStage = { ...graphSelection, stageId: "import-beacon", graphRevision: graph.revision };
    const inspectStage = { method: "sarga/pipelines/graph", input: pinnedStage,
        grantAction: "pipeline.inspect", result: graph };
    await withReviews(target, [
        { method: "sarga/pipelines/graph", input: graphSelection, grantAction: "pipeline.inspect", result: graph },
        { ...inspectStage, result: { ...graph, revision: "different-graph" } },
        inspectStage,
        artefacts(target, [staleInput, currentInput]),
        { method: "sarga/pipelines/run", input: { ...pinnedStage, inputBindings: { asset: mesh } }, grantAction: "pipeline.stage", result: run },
        { method: "sarga/artefacts/open", input: content, result: opened(content, "Saved Unreal asset") },
    ], async creative => {
        let picked: ActionContextSelection | undefined;
        const handlers = new Map(creative.contextualHandlers(async () => {}, async selection => { picked = selection; }));
        const invoke = (id: string, selection: typeof graphSelection) => handlers.get(id)!({
            selection: { subject: { workflow: { pipeline: { request: selection } } } }, scope: {},
            action: { id, label: id, candidates: [] },
            candidate: { label: entry.name, target, requiresGradlePreparation: false,
                workflow: { pipeline: selection, artefacts: [], logUris: [] } },
        });
        const view = invoke("pipeline.view", graphSelection);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await chooseQuickPickItem(portFile, "Pipeline stage actions", "Import Beacon");
        await view;
        assert.deepEqual(picked, { workspace: target.workspace, subject: { workflow: { pipeline: {
            request: { ...pinnedStage, grant: undefined }, graph,
        } } } });

        const stale = assert.rejects(invoke("pipeline.run-stage", pinnedStage), /selected graph or stage changed/u);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await stale;

        const exact = invoke("pipeline.run-stage", pinnedStage);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await chooseQuickPickItem(portFile, "Saved input for asset", mesh.format);
        await assertDialog(portFile, "Run this pipeline selection?", mesh.receiptId!);
        await chooseDialogButton(portFile, "Run this pipeline selection?", "Approve");
        await chooseQuickPickItem(portFile, "Open pipeline stage receipt", "import-beacon · content");
        await exact;
        await expectEvidence("Saved Unreal asset");
    });
    const runReviewed = (creative: VsCodeCreativeViews, selection: typeof graphSelection) =>
        new Map(creative.contextualHandlers(async () => {})).get("pipeline.run")!({
            selection: { subject: { workflow: { pipeline: { request: selection } } } }, scope: {},
            action: { id: "pipeline.run", label: "Run", candidates: [] },
            candidate: { label: entry.name, target, requiresGradlePreparation: false,
                workflow: { pipeline: selection, artefacts: [], logUris: [] } },
        });
    const changed = { ...currentInput, metadata: { ...currentInput.metadata, workflowGraphRevision: "previous-graph" } };
    const preview = { ...graph, diagnostics: [{ code: "MISSING_UPSTREAM_RECEIPT", severity: "warning",
        message: "Export Beacon for this graph revision before importing it." }] };
    await withReviews(target, [{ ...inspectStage, result: preview }, artefacts(target, [changed])], async creative => {
        const run = assert.rejects(runReviewed(creative, pinnedStage),
            /Run export-mesh to save a matching receipt for asset/u);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await run;
    });

    const authored: PipelineGraph = {
        pipeline, revision: pipeline.identity, resolved: false, diagnostics: [], dependencies: {},
        nodes: [{ id: "export-mesh", label: "Export Beacon", inputTypes: {}, outputTypes: { mesh: mesh.format },
            destination: "blender", parameterTypes: { collection: "text" } }],
        handoffs: [],
    };
    const browseYaml = { method: "sarga/pipelines/list", input: { target, cursor: undefined, savedYamlOnly: true }, result: page([entry]) };
    const inspectYaml = { method: "sarga/pipelines/graph", input: { ...graphSelection, authoredPreview: true },
        grantAction: "pipeline.inspect", result: authored };
    await withReviews(target, [browseYaml, inspectYaml, { ...browseYaml, result: page([]) }], async () => {
        const view = vscode.commands.executeCommand("sarga.viewPipeline");
        await chooseQuickPickItem(portFile, "Sarga Pipelines", entry.name);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await view;
        await expectTab("Sarga Pipelines");

        await assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.runPipeline")), /no runnable saved YAML/u);
    });

    const openGraph = { method: "sarga/pipelines/graph", input: graphSelection, grantAction: "pipeline.inspect", result: graph };
    const complete: PipelineRun = { states: { "export-mesh": "reused", "import-beacon": "completed" }, evidence: [content],
        diagnostics: [] };
    const interrupted: PipelineRun = {
        states: { "export-mesh": "completed", "import-beacon": "unexecuted" }, evidence: [mesh],
        diagnostics: [{ code: "PIPELINE_TOOL_STOPPED", severity: "error", message: "The Unreal tool stopped after the export." }],
    };
    const runWhole = { method: "sarga/pipelines/run",
        input: { ...graphSelection, stageId: undefined, graphRevision: graph.revision, inputBindings: {} }, grantAction: "pipeline.run" };
    await withReviews(target, [
        inspectStage, artefacts(target, [currentInput]),
        openGraph, { ...runWhole, result: complete },
        openGraph, { ...runWhole, result: undefined, snapshot: interrupted, failure: new Error(interrupted.diagnostics[0].message) },
    ], async creative => {
        const beforeInspect = runReviewed(creative, graphSelection);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Cancel");
        await beforeInspect;
        const withoutInput = runReviewed(creative, pinnedStage);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await dismissQuickInput(portFile, "Saved input for asset");
        await withoutInput;
        const whole = runReviewed(creative, graphSelection);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await chooseDialogButton(portFile, "Run this pipeline selection?", "Approve");
        await whole;
        await expectEvidence(content.uri, "export-mesh: reused");
        const stopped = assert.rejects(runReviewed(creative, graphSelection), /stopped after the export/u);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await chooseDialogButton(portFile, "Run this pipeline selection?", "Approve");
        await stopped;
        await expectEvidence(mesh.uri, "import-beacon: unexecuted", "PIPELINE_TOOL_STOPPED");
    });
}

async function verifyAsset(target: TargetRef, portFile: string, mesh: ArtefactRef, content: ArtefactRef) {
    const project = receipt(target, "course.uproject", "sarga.unreal.project", "course-project");
    const blocked: Diagnostic = { code: "UNREAL_TOOLCHAIN_REQUIRED", severity: "error", message: "Register the Unreal editor." };
    const recipe: AssetRecipe = {
        id: "reimport-beacon", revision: "beacon-recipe-1", action: "reimport", profile: "desktop",
        destination: "desktop-editor-play", inputs: [], outputs: [], settings: { collision: "preserve" }, prerequisites: [],
        native: { source: sourcePin(mesh), project: sourcePin(project), prior: sourcePin(content),
            packagePath: "/Game/Props/Beacon", settingsSchema: "unreal.reimport" },
    };
    const asset: AssetView = {
        asset: content, dependencies: [mesh], usedBy: [], variants: [], previews: [], settings: { collision: "preserve" },
        metadata: { name: "Beacon", availability: "current", workflowOutputId: "content", nativeAsset: "true",
            workflowGraphRevision: "course-content-graph-1", pipelineRef: ":course-content" },
        recipes: [{ ...recipe, id: "blocked-recipe", prerequisites: [blocked] }, recipe],
        provenance: {
            sources: [mesh.uri], graphUsages: ["course-content"], dependencies: [{ ...sourcePin(mesh), availability: "current" }],
            derivedVariants: [{ ...sourcePin(content), availability: "current" }],
            dependencyCatalogueAvailable: false, derivedVariantsComplete: false,
        }, diagnostics: [],
    };
    const converted = { ...asset, asset: receipt(target, "beacon-reimported.json", content.format, "beacon-reimported") };
    const inspect = { method: "sarga/assets/inspect", input: content, result: asset };
    const changedRecipe = { ...recipe, native: { ...recipe.native!, prior: { ...sourcePin(content), digest: "replaced-beacon" } } };
    await withReviews(target, [
        inspect,
        { ...inspect, result: { ...asset, recipes: [changedRecipe] } },
        inspect,
        { method: "sarga/assets/convert", input: { source: content, target, recipe: recipe.id, reviewedRecipe: recipe },
            grantAction: "asset.convert", result: converted },
    ], async creative => {
        const handlers = new Map(creative.contextualHandlers(async () => {}));
        const candidate: ContextualActionCandidate = { label: "Beacon", target, requiresGradlePreparation: false,
            evidence: { ref: content, assetRecipe: recipe } };
        const invoke = (id: string) => handlers.get(id)!({
            selection: { subject: { evidence: { asset: content } } }, scope: {},
            action: { id, label: id, candidates: [] }, candidate,
        });
        await invoke("asset.dependencies");
        await expectEvidence(`Dependency · ${mesh.receiptId}`);
        await assert.rejects(invoke("asset.reimport"), /asset receipt or recipe changed/u);
        const exact = invoke("asset.reimport");
        await assertDialog(portFile, "Apply this SDK asset recipe?", `Prior asset · ${content.receiptId} · ${content.identity}`);
        await assertDialog(portFile, "Apply this SDK asset recipe?", "collision = preserve");
        await chooseDialogButton(portFile, "Apply this SDK asset recipe?", "Approve");
        await exact;
        await expectEvidence(converted.asset.identity);
    });
    const root = vscode.Uri.parse(target.workspace.root);
    const material = vscode.Uri.joinPath(root, "BeaconMaterial.sarga");
    const surface = vscode.Uri.joinPath(root, "BeaconSurface.sarga");
    const authored = "val material = 12\n";
    await vscode.workspace.fs.writeFile(material, Buffer.from(authored));
    await vscode.workspace.fs.writeFile(surface, Buffer.from("val surface = 5\n"));
    const authoredLocation = { uri: material.toString(), range: { start: 4, end: 12 },
        contentDigest: createHash("sha256").update(authored).digest("hex") };
    const recorded = { ...asset, asset: { ...content, source: authoredLocation } };
    const multiple = { ...asset, provenance: { ...asset.provenance!, sources: [material.toString(), surface.toString()] } };
    try {
        await withReviews(target, [
            { ...inspect, result: { ...asset, provenance: undefined } },
            { ...inspect, result: multiple },
            { ...inspect, result: multiple },
            { ...inspect, result: recorded },
        ], async creative => {
            const handlers = new Map(creative.contextualHandlers(async () => {}));
            const selected: ContextualActionCandidate = { label: "Beacon", target, requiresGradlePreparation: false, evidence: { ref: content } };
            const invoke = async (id: string, candidate: ContextualActionCandidate = selected) => handlers.get(id)!({
                selection: { subject: { target } }, scope: {}, action: { id, label: id, candidates: [] }, candidate,
            });
            await assert.rejects(invoke("asset.source", { ...selected, evidence: undefined }), /exact saved Sarga result/u);
            await assert.rejects(invoke("asset.reimport"), /exact SDK recipe/u);
            await assert.rejects(invoke("results.open-native"), /exact verified native media receipt/u);
            await assert.rejects(invoke("results.render"), /SDK-supported media action/u);
            await assert.rejects(invoke("asset.source"), /did not report a source/u);
            const cancel = invoke("asset.source");
            await dismissQuickInput(portFile, "Sarga asset source");
            await cancel;
            const choice = invoke("asset.source");
            await chooseQuickPickItem(portFile, "Sarga asset source", surface.toString());
            await choice;
            assert.equal(vscode.window.activeTextEditor?.document.uri.toString(), surface.toString());
            await invoke("asset.source");
            const editor = vscode.window.activeTextEditor;
            assert.ok(editor);
            assert.equal(editor.document.uri.toString(), material.toString());
            assert.equal(editor.document.getText(editor.selection), "material");
            const native = invoke("asset.open-native");
            await chooseDialogButton(portFile, "Open this output in its configured native tool?", "Cancel");
            await native;
        });
    } finally {
        for (const tab of vscode.window.tabGroups.all.flatMap(group => group.tabs)
            .filter(item => item.label === "BeaconMaterial.sarga" || item.label === "BeaconSurface.sarga")) {
            await vscode.window.tabGroups.close(tab);
        }
        await vscode.workspace.fs.delete(material);
        await vscode.workspace.fs.delete(surface);
    }
}

async function verifyStoryboard(target: TargetRef, portFile: string) {
    const ref = receipt(target, "arrival.json", "sdk-storyboard", "arrival-board");
    const shot = { id: "arrival", title: "Arrival shot", annotations: ["Establish the beacon"], cues: [], media: [],
        resolvedRange: { start: 4, endExclusive: 12 }, resolvedCues: [{ cueId: "entrance", trackId: "action", tick: 8 }] };
    const board: StoryboardView = { board: ref, title: "Arrival", revision: "arrival-1", shots: [shot], diagnostics: [], outputs: [],
        groups: [{ id: "sequence", title: "Arrival sequence", entries: [shot.id], description: "Establish the course entrance." }],
        timing: { clock: { ticksPerSecond: 24, originTick: 0 } } };
    const showcase = { ...board, board: { ...ref, target: { ...target, module: ":art" }, receiptId: "lighting-board" }, title: "Beacon lighting" };
    const galleryPage = { method: "sarga/storyboards/project", input: { workspace: target.workspace, cursor: undefined },
        result: { ...page([showcase], "course-gallery-next"), targetDiagnostics: [] } };
    const openBoard = { method: "sarga/storyboards/open", input: ref, result: board };
    const noPresentation = {
        method: "sarga/project/openPresentation",
        input: { root: target.workspace.root },
        result: undefined,
        failure: new Error("PRESENTATION_PROJECT_UNAVAILABLE: no Presentation project"),
    };
    await withReviews(target, [
        galleryPage,
        { ...galleryPage, input: { workspace: target.workspace, cursor: "course-gallery-next" },
            result: { ...page([board]), targetDiagnostics: [] } },
        openBoard,
        openBoard,
    ], async creative => {
        let picked: ActionContextSelection | undefined;
        const handlers = new Map(creative.contextualHandlers(async () => {}, async selection => { picked = selection; }));
        const gallery = handlers.get("storyboard.gallery")!({
            selection: { subject: { resource: target.workspace.root } }, scope: { workspace: target.workspace },
            action: { id: "storyboard.gallery", label: "View Storyboards", candidates: [] },
        });
        await chooseQuickPickItem(portFile, "Sarga project storyboards", board.title);
        await chooseQuickPickItem(portFile, "Storyboard actions", shot.title);
        await gallery;
        await expectTab("Sarga storyboards");
        assert.deepEqual(picked, { workspace: target.workspace, subject: { evidence: { storyboard: { board: ref, shotId: shot.id } } } });

        await handlers.get("storyboard.open-shot")!({
            selection: picked!, scope: { workspace: target.workspace },
            action: { id: "storyboard.open-shot", label: "Open Selected Shot", candidates: [] },
            candidate: { label: shot.title, requiresGradlePreparation: false, target, evidence: { ref, shotId: shot.id } },
        });
        await expectTab(shot.title);
    });
    const source = vscode.Uri.joinPath(vscode.Uri.parse(target.workspace.root), "arrival-board-source.json");
    const bytes = Buffer.from(JSON.stringify({ title: "Arrival", groups: board.groups, shots: board.shots }));
    await vscode.workspace.fs.writeFile(source, bytes);
    try {
        const authored = { ...board, sdkIdentity: { id: "arrival-board", kind: "cinematic", subject: "Course",
            source: source.toString(), sourceDigest: createHash("sha256").update(bytes).digest("hex") } };
        await withReviews(target, [
            noPresentation,
            { ...galleryPage, result: { ...page([showcase, authored]), targetDiagnostics: [] } },
            { ...openBoard, result: authored },
        ], async () => {
            await vscode.commands.executeCommand("sarga.openStoryboardSource", source);
            await expectTab(board.title);
        });
    } finally {
        await vscode.workspace.fs.delete(source);
    }
}

async function verifyMedia(target: TargetRef, portFile: string) {
    const scene = receipt(target, "beacon.blend", "sarga.blender.workspace-blend", "beacon-scene");
    const output = receipt(target, "beacon-frames", "sarga.blender.rendered-frame-files", "beacon-render");
    const choice: MediaRenderChoice = {
        id: "beacon-main", revision: "beacon-render-1", graphRevision: "course-content-graph-1", inputRevision: "course-inputs-1",
        pass: "beauty", product: "main", planes: ["beauty"], profile: "sarga.blender.render-tool", profileRevision: "blender-pin",
        clock: { timelineId: "beacon-clock", unit: "frames", numerator: 24, denominator: 1 },
        ranges: [{ unit: "frames", start: 4, endExclusive: 12 }], formats: ["png"], prerequisites: [],
    };
    const reviewed = { ...choice, review: { planId: "beacon-render-plan", planRevision: "render-review-1" } };
    const selection = { target, source: scene, firstFrame: 8, lastFrame: 9, renderChoice: choice };
    const result: RenderResult = { outputs: [output], missingFrames: [], diagnostics: [],
        frameOutcomes: [{ range: { unit: "frames", start: 8, endExclusive: 10 }, state: "rendered", receipt: output }] };
    const frame = { pass: "beauty", profile: choice.profile, ordinal: 8, product: "main" };
    const handoff: MediaHandoffPlan = {
        selection: { source: output, frame }, format: "PNG",
        tools: [{ id: "blender", profile: choice.profile, revision: choice.profileRevision }], prerequisites: [],
        review: { planId: "beacon-open-frame", planRevision: "beacon-open-1" },
    };
    await withReviews(target, [
        { method: "sarga/media/renderOptions", input: { target, source: scene }, result: [choice] },
        { method: "sarga/media/renderOptions", input: selection, result: [reviewed] },
        { method: "sarga/media/render", input: { ...selection, renderChoice: reviewed, variant: choice.pass, profile: choice.profile },
            grantAction: "media.render", result },
        { method: "sarga/media/handoffPlan", input: { source: output, frame }, result: handoff },
        { method: "sarga/media/handoffOpen", input: { plan: handoff }, grantAction: "media.open-native", result: "Opened Beacon frame 8" },
    ], async creative => {
        const handlers = new Map(creative.contextualHandlers(async () => {}));
        const invoke = (id: string, ref: ArtefactRef, evidence: NonNullable<ContextualActionCandidate["evidence"]>) =>
            handlers.get(id)!({
                selection: { subject: { evidence: { result: ref } } }, scope: { workspace: target.workspace },
                action: { id, label: id, candidates: [] },
                candidate: { evidence, label: ref.format, requiresGradlePreparation: false, target },
            });
        const media: MediaRequest = { target, source: scene };
        const render = invoke("results.render", scene, { ref: scene, media });
        await chooseQuickPickItem(portFile, "Sarga render product and profile", "main");
        await fillInputBox(portFile, "Render frame range", "9:8");
        await assertInputValidation(portFile, "Render frame range", "Enter an ordered interval");
        await enter(portFile, "Render frame range", "8:9");
        await chooseDialogButton(portFile, "Render the selected range?", "Approve");
        await render;
        await expectEvidence(output.uri, "8–9 · rendered");

        const open = invoke("results.open-native", output, { ref: output, nativeMedia: { source: output, frame } });
        await chooseDialogButton(portFile, `Open PNG in blender (${choice.profile})?`, "Approve");
        await open;
        await expectEvidence("blender", "Opened Beacon frame 8");
    });
}

async function expectTab(title: string): Promise<vscode.Tab> {
    for (let attempt = 0; attempt < 100; attempt++) {
        const tab = vscode.window.tabGroups.all.flatMap(group => group.tabs).find(tab => tab.label === title);
        if (tab) return tab;
        await delay(50);
    }
    assert.fail(`The editor did not open "${title}".`);
}

async function withReviews(target: TargetRef, replies: readonly ReviewReply[], scenario: (creative: VsCodeCreativeViews) => Promise<void>,
    extension?: vscode.Uri) {
    const sdk = sdkReviews(target, replies);
    const views = new ReadOnlyViews();
    const creative = new VsCodeCreativeViews({
        activeTarget: async () => target, workspaceFor: async () => target.workspace,
    }, sdk.requests, views, extension);
    const bindings = creative.bind();
    try {
        await scenario(creative);
        sdk.verify();
    } catch (failure) {
        const details = failure instanceof Error ? failure.stack ?? failure.message : String(failure);
        throw new Error(`${details}\nNext expected SDK request: ${sdk.next()}`);
    } finally {
        for (const binding of bindings) binding.dispose();
        views.dispose();
    }
}

function receipt(target: TargetRef, name: string, format: string, receiptId: string): ArtefactRef {
    return { target, uri: vscode.Uri.joinPath(vscode.Uri.parse(target.workspace.root), name).toString(),
        identity: `${receiptId}-digest`, format, receiptId };
}

function sourcePin(ref: ArtefactRef) {
    assert.ok(ref.receiptId);
    return { receiptId: ref.receiptId, digest: ref.identity };
}

function opened(ref: ArtefactRef, representation: string): ArtefactView {
    return { ref, entries: [], diagnostics: [], metadata: {}, representation, reconstructed: false, sources: [], dependencyReceiptIds: [] };
}

function page<T>(items: readonly T[], next?: string): Page<T> {
    return { items, next, revision: "creative-inventory-1" };
}

function artefacts(target: TargetRef, items: readonly ArtefactSummary[]): ReviewReply {
    return { method: "sarga/artefacts/list", input: { target, format: undefined, cursor: undefined }, result: page(items) };
}

async function enter(portFile: string, title: string, value: string) {
    await fillInputBox(portFile, title, value);
    await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
}

async function expectEvidence(...parts: string[]): Promise<string> {
    const visible = vscode.window.activeTextEditor?.document;
    assert.equal(visible?.uri.scheme, "sarga-evidence");
    const text = visible?.getText() ?? "";
    for (const part of parts) assert.ok(text.includes(part), `Missing visible evidence: ${part}`);
    await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
    return text;
}
