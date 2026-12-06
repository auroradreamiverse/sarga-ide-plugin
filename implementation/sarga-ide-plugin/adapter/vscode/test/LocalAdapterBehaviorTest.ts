import { strict as assert } from "node:assert";
import { mkdtemp, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, sep } from "node:path";
import { PassThrough } from "node:stream";
import { afterEach, beforeEach, test } from "node:test";
import { pathToFileURL } from "node:url";
import type * as vscode from "vscode";
import { CancellationTokenSource, createMessageConnection, Emitter, ProgressType, ResponseError } from "vscode-jsonrpc/node";
import { URI, Utils } from "vscode-uri";
import type { ActionContextResult, ActionContextSelection, ContextualAction, PreparedActionContext } from "../src/ActionContextProtocol";
import type { ContextualActionInvocation } from "../src/VsCodeContextualActions";
import type { MediaView, StoryboardView } from "../src/CreativeProtocol";
import { OperationPhase } from "../src/SargaProtocol";
import type { ActionGrant, ArtefactRef, BuildAction, ProjectChange, ProjectSnapshot, RunDestination, TargetModel, TargetRef } from "../src/SargaProtocol";
import type { SavedRunConfiguration } from "../src/RunEntrySelections";
import type { PreparedEntryLaunch } from "../src/VsCodeRunDebugViews";
import { acceptPrompt, assertDialog, assertQuickPickActions, assertWorkbenchNotification, chooseDialogButton, chooseQuickPickItem, fillInputBox } from "./local/EditorPrompts";
import { registerEditorHost } from "./local/registerEditorHost";
import { assertWebview } from "./local/EditorWebviews";

// The native editor API is the only substituted host. The scenarios exercise the production
// adapter classes, actual local files, message framing, the packaged DAP and emitted webview code.
registerEditorHost();

const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
const { verifyCreativeReviews } = require("./verifyCreativeReviews") as typeof import("./verifyCreativeReviews");
const { verifyDeliveryReviews } = require("./verifyDeliveryReviews") as typeof import("./verifyDeliveryReviews");
const { verifyDestinationBuild } = require("./verifyDestinationBuild") as typeof import("./verifyDestinationBuild");
const { verifyEvidenceLinks, verifyScopedResults } = require("./verifyEvidenceLinks") as typeof import("./verifyEvidenceLinks");
const { verifyProjectReviews } = require("./verifyProjectReviews") as typeof import("./verifyProjectReviews");
const { verifyRunDebugHandoff } = require("./verifyRunDebugHandoff") as typeof import("./verifyRunDebugHandoff");
const { verifyRuntimeCaptureReview } = require("./verifyRuntimeCaptureReview") as typeof import("./verifyRuntimeCaptureReview");
const { verifyRuntimeInspection } = require("./verifyRuntimeInspection") as typeof import("./verifyRuntimeInspection");
const { verifyTestAdmission } = require("./verifyTestAdmission") as typeof import("./verifyTestAdmission");
const { verifyNativeTestController } = require("./TestControllerHostEntry") as typeof import("./TestControllerHostEntry");
const { ReadOnlyViews } = require("../src/ReadOnlyViews") as typeof import("../src/ReadOnlyViews");
const { SargaRequests } = require("../src/SargaRequests") as typeof import("../src/SargaRequests");
const { VsCodeActionPreparation } = require("../src/VsCodeActionPreparation") as typeof import("../src/VsCodeActionPreparation");
const { VsCodeTargetDetails } = require("../src/VsCodeTargetDetails") as typeof import("../src/VsCodeTargetDetails");
const { VsCodeRunConfigurations } = require("../src/VsCodeRunConfigurations") as typeof import("../src/VsCodeRunConfigurations");
const { VsCodeContextualActions } = require("../src/VsCodeContextualActions") as typeof import("../src/VsCodeContextualActions");
const { VsCodeEditReview } = require("../src/VsCodeEditReview") as typeof import("../src/VsCodeEditReview");
const { ProjectTreeInventory } = require("../src/ProjectTreeInventory") as typeof import("../src/ProjectTreeInventory");
const { VsCodeProjectTree } = require("../src/VsCodeProjectTree") as typeof import("../src/VsCodeProjectTree");
const { StoryboardPlayback, playbackTimeline, playbackFrameRequest } = require("../src/StoryboardPlayback") as typeof import("../src/StoryboardPlayback");

const local = "node-editor";
const adapter = URI.file(process.cwd()) as vscode.Uri;
let directory: string;
let root: vscode.Uri;
let context: vscode.ExtensionContext;

beforeEach(async () => {
    directory = await realpath(await mkdtemp(join(tmpdir(), "sarga-adapter-behavior-")));
    const uri = URI.file(directory);
    root = uri as vscode.Uri;
    editor.resetEditor(uri);
    const values = new Map<string, unknown>();
    context = {
        extensionUri: adapter,
        workspaceState: {
            get: (key: string, fallback?: unknown) => values.get(key) ?? fallback,
            update: async (key: string, value: unknown) => { values.set(key, value); },
            keys: () => [...values.keys()],
        },
        asAbsolutePath(path: string) {
            const debug = ["servers", "debug-protocol", "lib"].join(sep);
            if (path === join(debug, "*") && process.env.SARGA_TEST_DAP_LIB) {
                return join(process.env.SARGA_TEST_DAP_LIB, "*");
            }
            return join(adapter.fsPath, path);
        },
    } as unknown as vscode.ExtensionContext;
});

afterEach(async () => {
    editor.resetEditor(URI.file(directory));
    await rm(directory, { recursive: true, force: true });
});

test("reviews project and module creation, cancel and conflict before materialization", () => verifyProjectReviews(root, local));
test("pins destination-bound native builds and launches the exact primary receipt", () => verifyDestinationBuild(context, root, local));
test("forwards run, role, Stop and reviewed attach to the native adapter", () => verifyRunDebugHandoff(context, root, local));
test("keeps Test Explorer outcomes and retained retries on the reviewed cell", () => verifyNativeTestController(root, local));
test("checks contextual test admission, retry rejection and saved comparison", () => verifyTestAdmission(root, local));
test("reviews the exact package receipt and preserves delivery diagnostics", () => verifyDeliveryReviews(context, root, local));
test("keeps evidence links local and selects only the requested source and stages", async () => {
    await verifyEvidenceLinks(context, root);
    await verifyScopedResults(root, local);
});
test("reviews runtime checkpoints, exact frame scope and saved trace handoffs", async () => {
    await verifyRuntimeInspection(root, local);
    await verifyRuntimeCaptureReview(root, local);
});
test("reviews creative inputs, lineage, storyboard media and playback", () => verifyCreativeReviews(root, local, adapter));

test("plays a negative storyboard count-in and refuses an image outside the saved bundle", async () => {
    const ref = target("course");
    const declared: ArtefactRef = { target: ref, uri: Utils.joinPath(URI.file(directory), "counter").toString(),
        identity: "count-in-digest", receiptId: "count-in", format: "unreal.storyboard.media" };
    const outside: ArtefactRef = { target: ref, uri: Utils.joinPath(URI.file(directory), "archive.png").toString(),
        identity: "other-frame", format: "png" };
    const good: ArtefactRef = { ...outside, uri: Utils.joinPath(URI.parse(declared.uri), "frame-0000.png").toString() };
    const timebase = { timelineId: "count-in-clock", unit: "frames", numerator: 1, denominator: 12 };
    const ranges = [{ unit: "frames", start: -1, endExclusive: 1 }];
    const media: MediaView = { source: declared, profile: "verified-unreal-editor", kind: "media", timebase, availableRanges: ranges,
        capabilities: { revision: "desktop-12", available: [], unavailable: {} },
        metadata: { pass: "main", mediaAvailability: "available" }, diagnostics: [], settings: {}, variants: [] };
    const board: StoryboardView = { board: { ...declared, format: "sdk-storyboard" }, title: "Count-in and recovery", revision: "v2",
        diagnostics: [], outputs: [declared], groups: [], shots: [], savedPreviews: [{
            boardId: "board-course", boardRevision: "v2", entryId: "board-course",
            content: { uri: declared.uri, digest: declared.identity, receiptId: declared.receiptId, format: declared.format },
            sourceRefs: [declared.uri], availability: "current", actionRevision: "count-in-reviewed",
            profileId: "verified-unreal-editor", profileRevision: "12", operationId: "captured", timebase, ranges,
        }] };
    const views = new ReadOnlyViews();
    const seen: (number | undefined)[] = [];
    const storyboard = new StoryboardPlayback({
        async read<T>(method: string, value: unknown): Promise<T> {
            const request = value as { source: ArtefactRef; target: TargetRef; firstFrame?: number; lastFrame?: number };
            assert.equal(method, "sarga/media/preview");
            assert.deepEqual(request.source, declared);
            assert.deepEqual(request.target, ref);
            assert.equal(request.firstFrame, request.lastFrame);
            seen.push(request.firstFrame);
            if (request.firstFrame === undefined) return media as T;
            const preview = request.firstFrame < 0 ? outside : good;
            return { ...media, resource: preview.uri, preview } as T;
        },
    }, views, Utils.joinPath(URI.parse(adapter.toString()), "out", "src", "webview", "storyboard-player.js") as vscode.Uri);
    try {
        const timeline = playbackTimeline(timebase, ranges);
        assert.ok(timeline);
        assert.equal(playbackTimeline({ ...timebase, denominator: 0 }, ranges), undefined);
        assert.equal(playbackTimeline(timebase, [{ ...ranges[0], endExclusive: -1 }]), undefined);
        assert.equal(playbackFrameRequest({ type: "storyboard.frame.open", request: 1, frame: 9 }, timeline), undefined);
        await storyboard.open(board, undefined, () => "<h1>Count-in</h1>", [], false);
        await assertWebview(local, board.title, `document.querySelector('[data-timecode]').value === '-00:00:00.083 · frame -1' &&
            document.querySelector('[data-status]').textContent === 'Frame -1 is unavailable.'`);
        await assertWebview(local, board.title, `(() => { document.querySelector('[data-play]').click(); return true; })()`);
        await assertWebview(local, board.title, `document.querySelector('[data-play]').textContent === 'Play' &&
            document.querySelector('[data-frame]').alt === 'Frame 0'`);
        await assertWebview(local, board.title, `(() => {
            const frame = document.querySelector('[data-frame]');
            window.dispatchEvent(new MessageEvent('message', { data: { type: 'storyboard.frame.result', request: 1, frame: -1, uri: 'file:///archive.png' } }));
            return frame.alt === 'Frame 0' && !frame.hidden;
        })()`);
        await assertWebview(local, board.title, `(() => {
            const frame = document.querySelector('[data-frame]');
            frame.dispatchEvent(new Event('error'));
            return frame.hidden && document.querySelector('[data-status]').textContent.includes('could not be displayed');
        })()`);
        assert.deepEqual(seen, [undefined, -1, 0]);
    } finally { views.dispose(); }
});

test("opens only the clicked target's verified dependency and source link", async () => {
    const first = target("lighting");
    const clicked = target("review");
    const workspaceRoot = URI.file(directory);
    const declaration = Utils.joinPath(workspaceRoot, "sarga.project.json");
    const sources = Utils.joinPath(workspaceRoot, "src", "Review.sarga").toString();
    const library: ArtefactRef = { target: first, uri: Utils.joinPath(workspaceRoot, "math.jar").toString(), identity: "verified-library-digest", format: "jar" };
    const model = info(clicked, { dependencies: [{ coordinate: "course:math:1", kind: "jvmModule", sources, scope: "compile", binary: library }] });
    const snapshot = project(clicked, [info(first), model]);
    const views = new ReadOnlyViews();
    const seen: string[] = [];
    const detail = new VsCodeTargetDetails({
        projectFor: async () => ({ root: clicked.workspace.root, project: snapshot, needsImport: false, diagnostics: [] }),
    }, {
        command: (_name, _callback) => ({ dispose() {} }),
        async read<T>(method: string, input: unknown): Promise<T> {
            seen.push(method);
            if (method === "sarga/project/current") {
                assert.deepEqual(input, clicked.workspace);
                return snapshot as T;
            }
            assert.equal(method, "sarga/artefacts/open");
            assert.deepEqual(input, { ...library, target: clicked });
            return { ref: library, representation: "math/Curve.class", diagnostics: [] } as T;
        },
    }, views);
    await writeFile(declaration.fsPath, "{}");
    try {
        const opening = detail.open(root, clicked);
        await chooseQuickPickItem(local, "Inspect compiled dependency (optional)", "course:math:1");
        await opening;
        const evidence = editor.workspace.textDocuments.map(document => document.getText());
        assert.ok(evidence.some(text => text.includes("Sarga target · review") && text.includes(sources) &&
            text.includes("Compiled reference: jar · verified-library-digest") && !text.includes(": · lighting")));
        assert.ok(evidence.some(text => text.includes("math/Curve.class")));
        assert.deepEqual(seen, ["sarga/project/current", "sarga/artefacts/open"]);
    } finally {
        views.dispose();
    }
});

test("keeps declined Gradle preparation idle and re-reviews the exact refreshed target", async () => {
    const original = target("review");
    const refreshed = { ...original, workspace: { ...original.workspace, revision: 2 }, graphFingerprint: "prepared-graph" };
    const candidate = { label: "Review", target: original, requiresGradlePreparation: true, preparationFingerprint: "prepare-review" };
    const action: ContextualAction = { id: "build.target", label: "Build Target", candidates: [candidate] };
    const invocation: ContextualActionInvocation = { selection: { workspace: original.workspace, subject: { target: original } },
        scope: { workspace: original.workspace }, action, candidate };
    const ready = { ...candidate, target: refreshed, requiresGradlePreparation: false };
    const prepared: PreparedActionContext = {
        project: project(refreshed), target: info(refreshed), reviewRequired: true, diagnostics: [],
        context: { scope: { workspace: refreshed.workspace }, actions: [{ ...action, candidates: [ready] }] },
    };
    let reply = prepared;
    let submissions = 0;
    const task = new VsCodeActionPreparation({
        async run<T>(method: string, input: unknown): Promise<T> {
            submissions++;
            assert.equal(method, "sarga/project/prepareAction");
            const { grant, selection } = input as { grant: ActionGrant; selection: unknown };
            assert.deepEqual(selection, { context: invocation.selection, actionId: action.id, candidate, source: undefined });
            assert.deepEqual({ ...grant, confirmation: undefined }, {
                workspace: original.workspace, action: "gradle.import", trusted: true,
                selectionFingerprint: candidate.preparationFingerprint, confirmation: undefined,
            });
            return reply as T;
        },
    });
    const review = async (choice: "Approve" | "Cancel") => {
        const result = task.prepare(invocation);
        void result.catch(() => {});
        await chooseDialogButton(local, "Prepare Gradle for Build Target?", choice);
        return result;
    };
    assert.equal(await review("Cancel"), undefined);
    assert.equal(submissions, 0);
    reply = { ...prepared, diagnostics: [{ code: "gradle.failed", severity: "error", message: "Invalid dependency declaration." }] };
    await assert.rejects(review("Approve"), /gradle\.failed: Invalid dependency declaration/u);
    reply = { ...prepared, target: info({ ...refreshed, target: "lighting" }) };
    await assert.rejects(review("Approve"), /did not return the same Sarga target/u);
    reply = prepared;
    const renewed = await review("Approve");
    assert.deepEqual(renewed, { selection: { workspace: refreshed.workspace, subject: { target: refreshed } },
        scope: prepared.context?.scope, action: prepared.context?.actions[0], candidate: ready });
    assert.equal(submissions, 3);
});

test("forwards operation progress and cancellation over real JSON-RPC streams", async () => {
    const inStream = new PassThrough();
    const out = new PassThrough();
    const client = createMessageConnection(inStream, out);
    const server = createMessageConnection(out, inStream);
    const cancellation = new CancellationTokenSource();
    const output = editor.window.createOutputChannel() as unknown as vscode.LogOutputChannel;
    const workflow = new SargaRequests(client, output);
    const progress = new ProgressType<{ operationId: string; sequence: number; stage: string; phase: OperationPhase; diagnostics: []; outputs: []; progress: number }>();
    let started!: () => void;
    const begin = new Promise<void>(resolve => { started = resolve; });
    server.onRequest("sarga/pipelines/run", async (message: { input: unknown; progressToken: string }, token) => {
        assert.deepEqual(message.input, { stageId: "review", graphRevision: "course-4" });
        await server.sendProgress(progress, message.progressToken, {
            operationId: "review-7", sequence: 1, stage: "review", phase: OperationPhase.Running,
            diagnostics: [], outputs: [], progress: 25,
        });
        await new Promise<void>(resolve => {
            const subscription = token.onCancellationRequested(() => { subscription.dispose(); resolve(); });
            started();
        });
        throw new ResponseError(-32800, "Cancelled the reviewed stage.");
    });
    server.onRequest("sarga/media/handoffPlan", () => ({ value: null, diagnostics: [] }));
    server.onRequest("sarga/artefacts/open", () => ({
        diagnostics: [{ code: "RECEIPT_EXPIRED", severity: "error", message: "Review the current receipt." }],
    }));
    client.listen();
    server.listen();
    try {
        const received: string[] = [];
        let observe!: () => void;
        const reported = new Promise<void>(resolve => { observe = resolve; });
        const work = workflow.run("sarga/pipelines/run", { stageId: "review", graphRevision: "course-4" },
            "Review stage", update => { received.push(update.operationId); observe(); }, cancellation.token);
        const refusal = assert.rejects(work, editor.CancellationError);
        await Promise.all([begin, reported]);
        const selected = workflow.pickOperation();
        await chooseQuickPickItem(local, "Active Sarga operation", "Review stage");
        assert.equal(await selected, "review-7");
        assert.deepEqual(received, ["review-7"]);
        cancellation.cancel();
        await refusal;
        assert.equal(await workflow.pickOperation(), undefined);
        await assert.rejects(workflow.read("sarga/media/handoffPlan", {}), /Sarga server returned no result/u);
        await assert.rejects(workflow.read("sarga/artefacts/open", {}), /RECEIPT_EXPIRED: Review the current receipt/u);
        await assert.rejects(workflow.read("sarga/pipelines/missing", {}), /Unhandled method/u);
    } finally {
        cancellation.dispose();
        client.dispose();
        server.dispose();
        inStream.destroy();
        out.destroy();
    }
});

test("refuses untrusted, stale or unavailable Gradle choices before forwarding a prepared action", async () => {
    const ref = target("course");
    const sourceFile = Utils.joinPath(URI.file(directory), "Course.sarga");
    const source = { uri: sourceFile.toString(), revision: 1, range: { start: 5, end: 14 } };
    const candidate = { label: "Course", target: ref, requiresGradlePreparation: true, preparationFingerprint: "prepare-course" };
    const action = { id: "build.target", label: "Build Course", candidates: [candidate] };
    const standalone = { id: "project.resolve-dependencies", label: "Resolve Gradle dependencies", candidates: [candidate] };
    const selection = { workspace: ref.workspace, subject: { resource: sourceFile.toString() } };
    const invocation = { selection, scope: { workspace: ref.workspace, source }, candidate, action };
    const next = { ...ref, workspace: { ...ref.workspace, revision: 2 } };
    const problem = { code: "gradle.unavailable", severity: "error" as const, message: "Selected profile is unavailable." };
    const live = { ...candidate, target: next, requiresGradlePreparation: false };
    const available = { ...live, label: "Development" };
    const missing = { ...live, label: "Shipping", diagnostic: problem };
    const refreshed = { scope: { workspace: next.workspace, source }, actions: [{ ...action, candidates: [available, missing] }] };
    const ready = { target: info(next), context: refreshed, project: project(next), diagnostics: [], reviewRequired: true };
    let response: PreparedActionContext = ready;
    let requests = 0;
    const preparation = new VsCodeActionPreparation({
        async run<T>(_method: string, input: unknown): Promise<T> {
            requests++;
            const { selection: pin } = input as { selection: { context: ActionContextSelection; source: typeof source } };
            assert.deepEqual(pin.context, selection);
            assert.deepEqual(pin.source, source);
            return response as T;
        },
    });
    const review = async (label?: string) => {
        const prepared = preparation.prepare(invocation);
        void prepared.catch(() => {});
        await assertDialog(local, "Prepare Gradle for Build Course?", "Course.sarga · 5–14");
        await chooseDialogButton(local, "Prepare Gradle for Build Course?", "Approve");
        if (label) await chooseQuickPickItem(local, "Review Build Course", label);
        return prepared;
    };
    const alreadyCurrent = { ...invocation, candidate: live };
    assert.equal(await preparation.prepare(alreadyCurrent), alreadyCurrent);
    await assert.rejects(preparation.prepare({ ...invocation, action: standalone, candidate: undefined }), /Select the target/u);
    await assert.rejects(preparation.prepare({ ...invocation, candidate: { ...candidate, preparationFingerprint: undefined } }), /fingerprint/u);
    editor.workspace.isTrusted = false;
    await assert.rejects(preparation.prepare(invocation), /Trust the workspace/u);
    editor.workspace.isTrusted = true;
    assert.equal(requests, 0);
    await preparation.prepare({ ...invocation, action: standalone, candidate: live });
    await assertWorkbenchNotification(local, "Gradle dependencies are current");
    assert.equal(requests, 0);

    response = { ...ready, reviewRequired: false };
    await assert.rejects(review(), /review this target after Gradle preparation/u);
    response = { ...ready, context: { ...refreshed, actions: [{ ...action, diagnostic: problem }] } };
    await assert.rejects(review(), /gradle\.unavailable/u);
    response = { ...ready, context: { ...refreshed, actions: [{ ...action, candidates: [{ ...available, target: ref }] }] } };
    await assert.rejects(review(), /no current choice/u);
    response = ready;
    await assert.rejects(review("Shipping"), /Selected profile is unavailable/u);
    assert.deepEqual((await review("Development"))?.candidate, available);
    const resolve = preparation.prepare({ ...invocation, action: standalone });
    await chooseDialogButton(local, "Resolve Gradle dependencies for the selected target?", "Approve");
    assert.equal(await resolve, undefined);
    await assertWorkbenchNotification(local, "Resolved Gradle dependencies");
    assert.equal(requests, 6);
});

test("reopens a named run on the same destination and requires a new review after its source moves", async () => {
    const ref = target("course");
    const file = Utils.joinPath(URI.file(directory), "Course.sarga");
    const authored = "package example\nfun arrival() = 1\n";
    await writeFile(file.fsPath, authored);
    const document = await editor.workspace.openTextDocument(file);
    const caret = document.positionAt(authored.indexOf("arrival"));
    await editor.window.showTextDocument(document, { selection: new editor.Range(caret, caret) });
    const build: BuildAction = {
        id: "unreal-package-course", variant: "development", roles: ["editor"],
        platform: "macos", architecture: "arm64", profile: "desktop", toolchain: "verified-unreal-editor",
        inputRevision: "build-input-12", stages: ["package"], prerequisites: [], selectionFingerprint: "build-review-12",
    };
    const destination: RunDestination = {
        id: "desktop-packaged", kind: "native", platform: "macos", architecture: "arm64", version: "5.8",
        capabilities: { revision: "desktop-12", available: ["run"], unavailable: {} },
        launchFormats: ["sarga.artifact.uri"], readiness: [], acceptsArguments: true, prerequisites: [],
    };
    const choice = { label: "Course", target: ref, entryId: ":course-play", role: "editor", buildAction: build, requiresGradlePreparation: false };
    const result: ActionContextResult = { scope: { workspace: ref.workspace },
        actions: [{ id: "game.run", label: "Run Game", candidates: [choice] }] };
    const launched: { launch: PreparedEntryLaunch; args?: readonly string[] }[] = [];
    const configurations = new VsCodeRunConfigurations(context.workspaceState, {
        async read<T>(method: string, value: unknown): Promise<T> {
            assert.equal(method, "sarga/actions/context");
            const selection = value as ActionContextSelection;
            assert.deepEqual(selection.workspace, ref.workspace);
            assert.ok("source" in selection.subject);
            assert.equal(selection.subject.source.uri, file.toString());
            return result as T;
        },
        command: (name, callback) => editor.commands.registerCommand(name, callback),
    }, {
        projectFor: async () => ({ root: ref.workspace.root, project: project(ref), diagnostics: [], needsImport: false }),
    }, {
        prepare: async invocation => invocation,
    }, {
        prepareEntry: async (invocation, debug, preferences) => {
            assert.equal(debug, false);
            assert.equal(invocation.candidate?.entryId, ":course-play");
            if (preferences?.destinationId) assert.equal(preferences.destinationId, destination.id);
            return { invocation, target: ref, inputs: { entry: ":course-play", role: "editor" }, destination, action: build };
        },
        launchEntry: async (launch, debug, args) => { assert.equal(debug, false); launched.push({ launch, args }); },
        reviewedDebugConfiguration: () => undefined,
        pickDebugStartup: async () => undefined,
    });
    const bindings = configurations.bind();
    try {
        const save = editor.commands.executeCommand("sarga.saveRunConfiguration");
        void save.catch(() => {});
        await chooseQuickPickItem(local, "Sarga Run and Debug Entry", "Run :course-play · : · course · development · editor · macos / arm64 / desktop");
        await fillInputBox(local, "Sarga Launch Arguments", '["-log","-SaveDir=Course Saves"]');
        await acceptPrompt();
        await fillInputBox(local, "Save Sarga Run Configuration", "Morning Course");
        await acceptPrompt();
        await save;
        const [saved] = context.workspaceState.get<readonly SavedRunConfiguration[]>("sarga.savedRunConfigurations", []);
        assert.ok(saved);
        assert.equal(saved.destinationId, "desktop-packaged");
        assert.deepEqual(saved.arguments, ["-log", "-SaveDir=Course Saves"]);
        assert.equal(launched.length, 0);

        await editor.commands.executeCommand("workbench.action.closeActiveEditor");
        await writeFile(file.fsPath, "// new line before the entry\n" + authored);
        for (const decision of ["Cancel", "Continue"]) {
            const opening = editor.commands.executeCommand("sarga.runSavedConfiguration");
            void opening.catch(() => {});
            await chooseQuickPickItem(local, "Saved Sarga Run Configurations", "Morning Course");
            await chooseDialogButton(local, "Review changes to “Morning Course”?", decision);
            await opening;
            assert.equal(launched.length, decision === "Continue" ? 1 : 0);
        }
        assert.equal(launched[0].launch.destination.id, saved.destinationId);
        assert.deepEqual(launched[0].args, saved.arguments);
        const invocation = launched[0].launch.invocation.selection.subject;
        assert.ok("source" in invocation);
        assert.equal(invocation.source.range.start, authored.indexOf("arrival") + "// new line before the entry\n".length);
    } finally {
        bindings.forEach(item => item.dispose());
    }
});

test("cancels the contextual picker on caret movement and refuses a changed resource choice", async () => {
    const ref = target("course");
    const sourcePath = Utils.joinPath(URI.file(directory), "Open.sarga");
    const clicked = Utils.joinPath(URI.file(directory), "Clicked.sarga");
    await writeFile(sourcePath.fsPath, "fun openSource() = 1\n");
    await writeFile(clicked.fsPath, "fun clickedSource() = 2\n");
    const doc = await editor.workspace.openTextDocument(sourcePath);
    await editor.window.showTextDocument(doc);
    const projects = new Emitter<ProjectChange>();
    let label = "Published target";
    const handedOff: ContextualActionInvocation[] = [];
    const selections: ActionContextSelection[] = [];
    const actions = new VsCodeContextualActions({
        projectFor: async () => ({ root: ref.workspace.root, project: project(ref), diagnostics: [], needsImport: false }),
        onProjectChanged: projects.event,
    }, {
        command: (name, callback) => editor.commands.registerCommand(name, callback),
        async read<T>(method: string, value: unknown): Promise<T> {
            assert.equal(method, "sarga/actions/context");
            selections.push(value as ActionContextSelection);
            return { scope: { workspace: ref.workspace }, actions: [{ id: "build.target", label: "Build Target",
                candidates: [{ label, target: ref, requiresGradlePreparation: false }] }] } as T;
        },
    }, new Map([["build.target", async invocation => { handedOff.push(invocation); }]]),
        () => undefined, async () => undefined, { prepare: async invocation => invocation });
    const bindings = actions.bind();
    try {
        const opening = editor.commands.executeCommand("sarga.actions");
        void opening.catch(() => {});
        await assertQuickPickActions(local, "Sarga Actions", ["Build Target"]);
        const moved = new editor.Position(0, 5);
        editor.selectRange(new editor.Range(moved, moved));
        await opening;
        assert.equal(handedOff.length, 0);
        assert.ok("source" in selections[0].subject);

        const outOfDate = editor.commands.executeCommand("sarga.resourceActions", clicked);
        void outOfDate.catch(() => {});
        await assertQuickPickActions(local, "Sarga Actions", ["Build Target"]);
        label = "Changed target";
        await chooseQuickPickItem(local, "Sarga Actions", "Build Target");
        await outOfDate;
        await assertWorkbenchNotification(local, "The Sarga selection changed.");
        assert.equal(handedOff.length, 0);
        assert.deepEqual(selections.slice(1).map(item => item.subject),
            [{ resource: clicked.toString() }, { resource: clicked.toString() }]);
    } finally {
        bindings.forEach(item => item.dispose());
        actions.dispose();
        projects.dispose();
    }
});

test("requires a fresh version and an explicit choice before applying multi-file source edits", async () => {
    const main = Utils.joinPath(URI.file(directory), "Course.sarga");
    const supporting = Utils.joinPath(URI.file(directory), "Support.sarga");
    await writeFile(main.fsPath, "val beacon = 1\n");
    await writeFile(supporting.fsPath, "val saved = beacon\n");
    const first = await editor.workspace.openTextDocument(main);
    const second = await editor.workspace.openTextDocument(supporting);
    const edit = (document: typeof first, line: number, start: number, end: number) => ({
        textDocument: { uri: document.uri.toString(), version: document.version },
        edits: [{ range: { start: { line, character: start }, end: { line, character: end } }, newText: "checkpoint" }],
    });
    const documentChanges = [edit(first, 0, 4, 10), edit(second, 0, 12, 18)];
    assert.throws(() => VsCodeEditReview.from({ changes: { [main.toString()]: documentChanges[0].edits } }), /without document versions/u);
    assert.throws(() => VsCodeEditReview.from({ documentChanges: [edit(first, 0, 4, 500)] }), /selected Sarga source changed/u);
    assert.throws(() => VsCodeEditReview.from({ documentChanges: [documentChanges[0], documentChanges[0]] }), /selected Sarga source changed/u);
    const review = VsCodeEditReview.from({ documentChanges });
    const cancelled = review.approve("Rename Sarga Symbol");
    await assertDialog(local, "Review Rename Sarga Symbol", "Before: beacon");
    await chooseDialogButton(local, "Review Rename Sarga Symbol", "Cancel");
    assert.equal(await cancelled, false);
    const approved = review.approve("Rename Sarga Symbol");
    await chooseDialogButton(local, "Review Rename Sarga Symbol", "Apply");
    assert.equal(await approved, true);
    const result = review.workspaceEdit();
    assert.deepEqual([result.get(main as vscode.Uri)[0].newText, result.get(supporting as vscode.Uri)[0].newText],
        ["checkpoint", "checkpoint"]);
    await editor.window.showTextDocument(second);
    await editor.commands.executeCommand("workbench.action.closeActiveEditor");
    assert.throws(() => review.workspaceEdit(), /selected Sarga source changed/u);
    assert.equal(first.getText(), "val beacon = 1\n");
});

test("keeps loaded inventory pages, errors and refresh scoped to the declaring project", async () => {
    const course = target("course-editor");
    const detached = { ...course, workspace: { root: pathToFileURL(join(directory, "Detached")).href, id: "detached", revision: 1 } };
    const declaredModules = { ":": course.workspace.root, ":props": pathToFileURL(join(directory, "props")).href };
    const snapshot = { ...project(course), declaredModules, active: course };
    const changes = new Emitter<ProjectChange>();
    let response: "page" | "changed" | "repeated" | "error" | "wait" = "page";
    let unblock!: () => void;
    const reading = new Promise<void>(resolve => { unblock = resolve; });
    const inventory = new ProjectTreeInventory({
        async read<T>(method: string, value: unknown, signal?: vscode.CancellationToken): Promise<T> {
            assert.equal(method, "sarga/pipelines/list");
            const scope = value as { target: TargetRef; cursor?: string };
            assert.deepEqual(scope.target, course);
            assert.equal(scope.cursor, response === "wait" ? undefined : scope.cursor && "next");
            if (response === "error") throw new Error("SDK rejected the retained pipeline cursor");
            if (response === "wait") {
                assert.ok(signal);
                unblock();
                await new Promise<void>(resolve => signal.onCancellationRequested(resolve));
                assert.equal(signal.isCancellationRequested, true);
                return { revision: "inventory-1", items: [] } as T;
            }
            const last = !!scope.cursor;
            return { revision: response === "changed" ? "inventory-2" : "inventory-1",
                next: !last || response === "repeated" ? "next" : undefined,
                items: last ? [{ id: "detached-pipeline", name: "Imported pipeline" }] :
                    [{ id: "scenes", name: "Course Scenes", ref: {
                        target: course, uri: pathToFileURL(join(directory, "scenes.yaml")).href, identity: "declared-scenes", format: "yaml",
                    } }],
            } as T;
        },
    }, () => [], uri => URI.parse(uri).path);
    const tree = new VsCodeProjectTree({ onProjectChanged: changes.event }, inventory);
    tree.bind();
    const refreshes: (string | undefined)[] = [];
    const refreshListener = tree.onDidChangeTreeData(item => refreshes.push(item?.label as string | undefined));
    try {
        assert.equal(editor.registeredTree("sarga.projects"), tree);
        changes.fire({ root: course.workspace.root, project: snapshot, diagnostics: [], needsImport: false });
        changes.fire({ root: detached.workspace.root,
            diagnostics: [{ code: "MISSING_DIALECT", message: "Choose a project dialect", severity: "error" }], needsImport: true });
        const [studio, missing] = await tree.getChildren();
        assert.equal(missing.description, "Project unavailable");
        assert.equal((await tree.getChildren(missing))[0].tooltip, "MISSING_DIALECT\nChoose a project dialect");
        const [module, props] = await tree.getChildren(studio);
        assert.equal(props.resourceUri?.toString(), declaredModules[":props"]);
        assert.equal((await tree.getChildren(props))[0].label, "No declared targets");
        const [courseItem] = await tree.getChildren(module);
        assert.equal(tree.getTreeItem(courseItem).label, "course-editor");
        assert.match(String(courseItem.description), /Selected/u);
        assert.equal(courseItem.command?.command, "sarga.selectTarget");
        const categories = await tree.getChildren(courseItem);
        const pipelines = categories.find(item => item.label === "Pipelines")!;
        const runs = categories.find(item => item.label === "Active Runs")!;
        assert.equal((await tree.getChildren(runs))[0].label, "No active runs");
        tree.runsChanged(course);
        assert.equal(refreshes.at(-1), "Active Runs");
        const [pipeline, next] = await tree.getChildren(pipelines);
        assert.equal(pipeline.label, "Course Scenes");
        assert.equal(pipeline.contextValue, "sarga.entry");
        assert.ok(pipeline.selection.entry?.actionSubject);
        const [last] = await tree.getChildren(next);
        assert.equal(last.label, "Imported pipeline");
        assert.equal(last.contextValue, "sarga.summary");
        for (const invalid of ["repeated", "changed"] as const) {
            response = invalid;
            assert.match(String((await tree.getChildren(next))[0].label), /Refresh Sarga Projects/u);
        }
        response = "error";
        assert.equal((await tree.getChildren(next))[0].label, "SDK rejected the retained pipeline cursor");
        response = "wait";
        const pending = tree.getChildren(pipelines);
        await reading;
        await editor.commands.executeCommand("sarga.refreshInventory");
        assert.deepEqual(await pending, []);
        changes.fire({ root: course.workspace.root, project: { ...snapshot, workspace: { ...course.workspace, revision: 2 },
            targets: [info({ ...course, workspace: { ...course.workspace, revision: 2 } })] }, diagnostics: [], needsImport: false });
        assert.deepEqual(await tree.getChildren(pipelines), []);
        changes.fire({ root: course.workspace.root, diagnostics: [], needsImport: false });
        assert.deepEqual((await tree.getChildren()).map(item => item.selection.root), [detached.workspace.root]);
        assert.deepEqual(await tree.getChildren(studio), []);
    } finally {
        refreshListener.dispose();
        tree.dispose();
        changes.dispose();
    }
    assert.equal(editor.registeredTree("sarga.projects"), undefined);
});

function target(name: string): TargetRef {
    return { workspace: { root: pathToFileURL(directory + sep).href, id: "course", revision: 1 },
        module: ":", target: name, sdk: "sarga", graphFingerprint: "course-graph", dialect: "KOTLIN" };
}

function info(ref: TargetRef, fields: Partial<TargetModel> = {}): TargetModel {
    return { ref, buildActions: [], buildActionDiagnostics: [], profileIds: [], sources: [], outputs: [], dependencies: [],
        capabilities: { revision: "sdk-4", available: [], unavailable: {} }, ...fields };
}

function project(ref: TargetRef, targets = [info(ref)]): ProjectSnapshot {
    return { workspace: ref.workspace, dialect: ref.dialect, targets, problems: [] };
}
