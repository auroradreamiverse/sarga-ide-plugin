import { strict as assert } from "node:assert";
import { createHash } from "node:crypto";
import { mkdir, mkdtemp, readFile, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, sep } from "node:path";
import { PassThrough } from "node:stream";
import { afterEach, beforeEach, test } from "node:test";
import { pathToFileURL } from "node:url";
import type * as vscode from "vscode";
import { CancellationTokenSource, createMessageConnection, Emitter, ProgressType, ResponseError } from "vscode-jsonrpc/node";
import { URI, Utils } from "vscode-uri";
import type { ActionContextResult, ActionContextSelection, ContextualAction, ContextualActionCandidate, PreparedActionContext } from "../src/ActionContextProtocol";
import type { ContextualActionInvocation } from "../src/VsCodeContextualActions";
import type { MediaView, StoryboardView } from "../src/CreativeProtocol";
import { OperationPhase } from "../src/SargaProtocol";
import type { ActionGrant, ArtefactRef, BuildAction, BuildOutput, BuildRequest, BuildRunRequest, LaunchRequest, OperationProgress, ProjectChange, ProjectSnapshot, RunDestination, RunRef, RunSession, TargetModel, TargetRef, WorkspaceInventoryChange } from "../src/SargaProtocol";
import type { SavedRunConfiguration } from "../src/RunEntrySelections";
import type { PreparedEntryLaunch } from "../src/VsCodeRunDebugViews";
import { acceptPrompt, assertDialog, assertInputValidation, assertWorkbenchNotification, chooseDialogButton, chooseQuickPickItem, dismissQuickInput, fillInputBox, until } from "./local/EditorPrompts";
import { registerEditorHost } from "./local/registerEditorHost";
import { assertWebview, webviewTabs } from "./local/EditorWebviews";

// The native editor API is the only substituted host. The scenarios exercise the production
// adapter classes, actual local files, message framing, the packaged DAP and emitted webview code.
registerEditorHost();

const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
const { verifyPresentationBrowse, verifyPresentationRejections, verifyPresentationPlayback, verifyPresentationExport,
    verifyPresentationReceipts, verifyPresentationWorkbench, verifyStoryboardComparison } = require("./verifyPresentationGallery") as typeof import("./verifyPresentationGallery");
const { verifyCreativeReviews } = require("./verifyCreativeReviews") as typeof import("./verifyCreativeReviews");
const { verifyDeliveryReviews } = require("./verifyDeliveryReviews") as typeof import("./verifyDeliveryReviews");
const { verifyDestinationBuild } = require("./verifyDestinationBuild") as typeof import("./verifyDestinationBuild");
const { verifyEvidenceLinks, verifyScopedResults } = require("./verifyEvidenceLinks") as typeof import("./verifyEvidenceLinks");
const { verifyRunDebugHandoff } = require("./verifyRunDebugHandoff") as typeof import("./verifyRunDebugHandoff");
const { verifyRuntimeCaptureReview } = require("./verifyRuntimeCaptureReview") as typeof import("./verifyRuntimeCaptureReview");
const { verifyRuntimeInspection } = require("./verifyRuntimeInspection") as typeof import("./verifyRuntimeInspection");
const { verifyTestAdmission } = require("./verifyTestAdmission") as typeof import("./verifyTestAdmission");
const { ReadOnlyViews } = require("../src/ReadOnlyViews") as typeof import("../src/ReadOnlyViews");
const { SargaRequests, reviewGrant } = require("../src/SargaRequests") as typeof import("../src/SargaRequests");
const { VsCodeActionPreparation } = require("../src/VsCodeActionPreparation") as typeof import("../src/VsCodeActionPreparation");
const { VsCodeTargetDetails } = require("../src/VsCodeTargetDetails") as typeof import("../src/VsCodeTargetDetails");
const { VsCodeRunConfigurations } = require("../src/VsCodeRunConfigurations") as typeof import("../src/VsCodeRunConfigurations");
const { VsCodeRunDebugViews } = require("../src/VsCodeRunDebugViews") as typeof import("../src/VsCodeRunDebugViews");
const { VsCodeContextualActions } = require("../src/VsCodeContextualActions") as typeof import("../src/VsCodeContextualActions");
const { VsCodeEditReview } = require("../src/VsCodeEditReview") as typeof import("../src/VsCodeEditReview");
const { VsCodeSourceActions } = require("../src/VsCodeSourceActions") as typeof import("../src/VsCodeSourceActions");
const { ProjectTreeInventory } = require("../src/ProjectTreeInventory") as typeof import("../src/ProjectTreeInventory");
const { ProjectTreeItem, VsCodeProjectTree } = require("../src/VsCodeProjectTree") as typeof import("../src/VsCodeProjectTree");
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

test("browses scoped Presentation gallery pages and opens the clicked authored panel", () => verifyPresentationBrowse(root, local));
test("rejects stale gallery pages and out-of-scope Presentation board identities", () => verifyPresentationRejections(root));
test("closes only the selected Presentation playback lease using its current revision", () => verifyPresentationPlayback(root, local));
test("stages animatic export only after reviewing the selected timing and encoding", () => verifyPresentationExport(root, local));
test("reopens Presentation and SDK receipts through their proper owner", () => verifyPresentationReceipts(root, local));

test("opens the exact standalone Presentation board through the project tree", () => {
    const sdk = target("lotus-ring");
    return verifyPresentationWorkbench(root, local, project({ ...sdk, workspace: { ...sdk.workspace, root: root.toString() } }));
});
test("keeps comparison positions through storyboard Full Screen and Escape", () => verifyStoryboardComparison(local));

test("uses one Settings editor for the current project and global defaults", async () => {
    const manifest = JSON.parse(await readFile("package.json", "utf8")) as {
        contributes: { commands: { command: string }[]; menus: Record<string, { command: string; when: string }[]> };
    };
    const entry = manifest.contributes.commands.filter(item => /settings/i.test(item.command));
    assert.deepEqual(entry.map(item => item.command), ["sarga.settings"]);
    const menu = manifest.contributes.menus;
    assert.equal(menu["view/title"].find(item => item.command === "sarga.settings")?.when, "view == sarga.projects");
    assert.equal(menu.commandPalette.find(item => item.command === "sarga.settings")?.when, "false");
    const { VsCodeSettings } = require("../src/VsCodeSettings") as typeof import("../src/VsCodeSettings");
    const { ReadOnlyViews } = require("../src/ReadOnlyViews") as typeof import("../src/ReadOnlyViews");
    const { assertWebview, webviewTabs } = require("./local/EditorWebviews") as typeof import("./local/EditorWebviews");
    const views = new ReadOnlyViews();
    const settings = new VsCodeSettings(views, {
        read: async <T>(method: string, input: unknown): Promise<T> => {
            assert.equal(method, "sarga/project/settings");
            const workspace = input as { id: string; root: string; revision: number };
            return { workspace, pages: [
                { title: "Project", records: [{ id: "project", label: "Project", fields: [
                    { label: "Source syntax", values: [workspace.id === "beacon-run" ? "Java" : "Kotlin"], source: "Project declaration" },
                ] }] },
                { title: "Targets", records: [{ id: "editor", label: "Editor", fields: [
                    { label: "Platform", values: ["macOS"], source: "Sarga game target" },
                ] }] },
            ] } as T;
        },
    });
    const kotlin = project(target("lotus-ring"));
    const beacon = target("beacon-run");
    const java = project({ ...beacon, dialect: "JAVA", workspace: { ...beacon.workspace, id: "beacon-run", revision: 2 } });
    try {
        settings.open(kotlin);
        await assertWebview(local, "Sarga Settings", 'document.querySelector("output")?.textContent === "Kotlin"');
        settings.select(java);
        await assertWebview(local, "Sarga Settings", 'document.querySelector("output")?.textContent === "Java"');
        await assertWebview(local, "Sarga Settings", `(() => {
            const targets = document.querySelector('[data-action="page:1"]');
            if (!targets) return false;
            targets.click();
            return true;
        })()`);
        await assertWebview(local, "Sarga Settings", 'document.querySelector("output")?.textContent === "macOS"');
        await assertWebview(local, "Sarga Settings", `(() => {
            document.querySelector('[data-action="global"]').click();
            return true;
        })()`);
        settings.select(kotlin);
        await assertWebview(local, "Sarga Settings", 'document.querySelector("h2")?.textContent === "Global Defaults"');
        settings.open(kotlin);
        assert.equal(webviewTabs().filter(panel => panel.label === "Sarga Settings").length, 1);
    } finally { views.dispose(); }
});

test("validates and reads back the user Java home without writing project settings", async () => {
    const { VsCodeSettings } = require("../src/VsCodeSettings") as typeof import("../src/VsCodeSettings");
    const { ReadOnlyViews } = require("../src/ReadOnlyViews") as typeof import("../src/ReadOnlyViews");
    const { assertWebview } = require("./local/EditorWebviews") as typeof import("./local/EditorWebviews");
    const settingsDirectory = await mkdtemp(join(tmpdir(), "sarga-settings-"));
    await mkdir(join(settingsDirectory, "bin"));
    await writeFile(join(settingsDirectory, "bin", "java"), "", { mode: 0o755 });
    await writeFile(join(settingsDirectory, "release"), 'JAVA_VERSION="21.0.9"\n');
    const config = editor.workspace.getConfiguration("sarga");
    const views = new ReadOnlyViews();
    const settings = new VsCodeSettings(views, { read: async () => assert.fail("Global settings must not query a project.") });
    const set = (path: string) => assertWebview(local, "Sarga Settings", `(() => {
        document.querySelector("#java-home").value = ${JSON.stringify(path)};
        document.querySelector("#java-settings").requestSubmit();
        return true;
    })()`);
    const status = (text: string) => assertWebview(local, "Sarga Settings",
        `document.querySelector("#java-home-status").textContent.includes(${JSON.stringify(text)})`);
    try {
        settings.open(undefined);
        await set("relative/path");
        await status("Enter an absolute JDK home path.");
        assert.equal(config.inspect("javaHome").globalValue, undefined);
        await assertWebview(local, "Sarga Settings", 'document.querySelector("#java-home").value === "relative/path"');
        await set(settingsDirectory);
        await status("Saved for Global Defaults.");
        assert.equal(config.inspect("javaHome").globalValue, settingsDirectory);
        await assertWebview(local, "Sarga Settings",
            `document.querySelector("#java-home").value === ${JSON.stringify(settingsDirectory)}`);
        await set("");
        await status("Saved for Global Defaults.");
        assert.equal(config.inspect("javaHome").globalValue, undefined);
    } finally {
        views.dispose();
        await config.update("javaHome", undefined, editor.ConfigurationTarget.Global);
        await rm(settingsDirectory, { recursive: true, force: true });
    }
});

test("reviews multiple module formatting changes together and refuses a stale buffer", async () => {
    const { VsCodeModuleFormatting } = require("../src/VsCodeModuleFormatting") as typeof import("../src/VsCodeModuleFormatting");
    const active = project(target("lotus-ring"));
    const edit = { range: { start: { line: 0, character: 0 }, end: { line: 0, character: 2 } }, newText: "" };
    const fixtures = ["Band.sarga", "Studio.sarga"].map(name => Utils.joinPath(root, name));
    const contents = ["  val band = 2", "  val studio = 2"];
    const folders = ["ring", "studio"].map(name => Utils.joinPath(root, name));
    const formatting = new VsCodeModuleFormatting({ projectFor: async () => ({
        root: active.workspace.root, project: active, diagnostics: [], needsImport: false,
    }) }, {
        command: editor.commands.registerCommand,
        async read<T>(method: string, input: unknown): Promise<T> {
            assert.equal(method, "sarga/authoring/formatModules");
            assert.deepEqual(input, { workspace: active.workspace, all: false, folders: folders.map(folder => folder.toString()) });
            return { workspace: active.workspace, issues: [], files: fixtures.map((uri, index) => ({
                uri: uri.toString(), digest: createHash("sha256").update(contents[index]).digest("hex"), edits: [edit],
            })) } as T;
        },
    });
    try {
        for (const [index, uri] of fixtures.entries()) await editor.workspace.fs.writeFile(uri, Buffer.from(contents[index]));
        const pending = formatting.format(folders, false, "Format Selected Modules");
        await chooseDialogButton(local, "Review Format Selected Modules", "Apply");
        await pending;
        for (const [index, uri] of fixtures.entries()) {
            assert.equal((await editor.workspace.openTextDocument(uri)).getText(), contents[index].trimStart());
        }
        await assert.rejects(formatting.format(folders, false, "Format Selected Modules"), /selected Sarga source changed/u);
    } finally {
        for (const uri of fixtures) await editor.workspace.fs.delete(uri);
    }
});

test("offers only permitted source refactors through native editor code actions", async () => {
    const { VsCodeSourceActions } = require("../src/VsCodeSourceActions") as typeof import("../src/VsCodeSourceActions");
    const ref = target("course");
    const projects = { projectFor: async () => ({ root: ref.workspace.root, project: project(ref), diagnostics: [], needsImport: false }) };
    const source = new VsCodeSourceActions({
        async read<T>(method: string): Promise<T> {
            assert.equal(method, "sarga/actions/context");
            return { actions: [
                { id: "source.extract", label: "Extract", candidates: [{ target: ref }] },
                { id: "source.inline", label: "Inline", candidates: [{ target: ref, diagnostic: { code: "unsupported" } }] },
                { id: "build.owning-target", label: "Build", candidates: [{ target: ref }] },
            ] } as T;
        },
    }, projects);
    const selected: string[] = [];
    const bindings = source.bindNative({ openSelection: async (_selection, action) => { if (action) selected.push(action); } });
    const uri = Utils.joinPath(root, "Beauty.sarga");
    try {
        await editor.workspace.fs.writeFile(uri, Buffer.from("val size = 1 + 2"));
        const document = await editor.workspace.openTextDocument(uri);
        const provider = editor.codeActionProvider("**/*.sarga") as vscode.CodeActionProvider;
        const range = new editor.Range(0, 11, 0, 16);
        const token = new CancellationTokenSource();
        const actions = await provider.provideCodeActions(
            document as unknown as vscode.TextDocument, range as unknown as vscode.Range,
            { diagnostics: [], triggerKind: 1, only: undefined }, token.token,
        );
        assert.deepEqual(actions?.map(action => "kind" in action ? action.title : ""), ["Extract"]);
        const first = actions?.[0] as vscode.CodeAction;
        await editor.commands.executeCommand(first.command!.command, ...first.command!.arguments ?? []);
        assert.deepEqual(selected, ["source.extract"]);
        token.dispose();
    } finally {
        for (const binding of bindings) binding.dispose();
        await editor.workspace.fs.delete(uri);
    }
});

test("shows the empty or unavailable test scope in Sarga Run", async () => {
    const { VsCodeTesting } = require("../src/VsCodeTesting") as typeof import("../src/VsCodeTesting");
    const { ReadOnlyViews } = require("../src/ReadOnlyViews") as typeof import("../src/ReadOnlyViews");
    const ref = target("course");
    let unavailable = false;
    const views = new ReadOnlyViews();
    const testing = new VsCodeTesting({
        read: async <T>(method: string, input: unknown): Promise<T> => {
            if (method === "sarga/artefacts/list") return { revision: "saved-1", items: [] } as T;
            assert.equal(method, "sarga/tests/discover");
            assert.deepEqual(input, ref);
            if (unavailable) throw new Error("The Unreal test provider requires a current editor build.");
            return [] as T;
        },
        run: async () => assert.fail("Discovery must not start a test."),
    }, views);
    const handler = new Map(testing.contextualHandlers()).get("test.run")!;
    const invocation: ContextualActionInvocation = {
        selection: { workspace: ref.workspace, subject: { target: ref } },
        scope: { workspace: ref.workspace },
        action: { id: "test.run", label: "Run Tests", candidates: [] },
        candidate: { label: ref.target, target: ref, requiresGradlePreparation: false },
    };
    try {
        for (const message of ["No tests in this scope.", "The Unreal test provider requires a current editor build."]) {
            const opening = handler(invocation);
            await chooseQuickPickItem(local, "Sarga test discovery source", "Project tests");
            await opening;
            assert.ok(editor.window.activeTextEditor?.document.getText().includes(message));
            unavailable = true;
        }
    } finally { views.dispose(); }
});

test("exposes Run through scoped project actions after removing the legacy launchers", () => {
    const manifest = require("../../package.json") as {
        contributes: { commands: readonly { command: string }[]; menus: Record<string, readonly { command: string }[]> };
    };
    const commands = manifest.contributes.commands.map(command => command.command);
    for (const id of ["buildAndRun", "runExisting", "runEntry", "runPipeline", "viewPipeline", "inspectArtefact", "debugGame", "debugEntry"]) {
        assert.ok(!commands.includes(`sarga.${id}`), id);
    }
    assert.ok(commands.includes("sarga.projectItem.run"));
    for (const scope of ["editor/title", "explorer/context"]) {
        assert.ok(!(manifest.contributes.menus[scope] ?? []).some(item => /sarga\.projectItem\.(run|debug)/u.test(item.command)));
    }
});

test("pins destination-bound native builds and launches the exact primary receipt", () => verifyDestinationBuild(context, root, local));
test("keeps unavailable Debug beside the reviewed Band Run and prevents launch", async () => {
    const { showAuthoredRunReview } = require("../src/VsCodeAuthoredRunView") as typeof import("../src/VsCodeAuthoredRunView");
    const { BuildHierarchyKind } = require("../src/BuildHierarchyProtocol") as typeof import("../src/BuildHierarchyProtocol");
    type Review = import("../src/BuildHierarchyProtocol").BuildItemReview;
    const owner = target("band");
    const query = { target: owner, itemId: "band", measurements: [], runScope: {} };
    const source = { uri: root.toString() + "Band.sarga", revision: 1, range: { start: 0, end: 4 }, contentDigest: "b".repeat(64) };
    const review: Review = { query, item: { id: "band", selector: ":band", kind: BuildHierarchyKind.Component,
        outputs: [], uses: [], usedBy: [] }, source, measurements: [], fingerprint: "exact-band", diagnostics: [], publicRun: true };
    const views = new ReadOnlyViews();
    try {
        await showAuthoredRunReview(views, query, async selected => {
            assert.deepEqual(selected, query);
            return review;
        }, async () => { throw new Error("No measurements queried."); }, async () => { throw new Error("Run must be reviewed."); },
        undefined, undefined, undefined, {
            showDebug: true,
            build: async () => { throw new Error("No build requested."); },
            debug: async () => { throw new Error("This provider cannot debug the Band component."); },
            debugProblem: () => "The Blender provider does not offer interactive stepping for Band.",
        });
        const panel = webviewTabs().find(view => view.label === "Sarga Run");
        assert.ok(panel);
        assert.equal(panel.evaluate('document.querySelector("[data-action=debug]").disabled'), true);
        assert.match(String(panel.evaluate('document.querySelector("[role=status]").textContent')), /Blender provider/u);
        assert.match(String(panel.evaluate('document.querySelector("article").textContent')), /Band\.sarga/u);
    } finally {
        views.dispose();
    }
});

test("keeps the native debugger state and stops in the exact Run tab", () => {
    const { trackRunDebugger, renderRunDebugger } = require("../src/VsCodeRunDebugger") as typeof import("../src/VsCodeRunDebugger");
    type State = import("../src/VsCodeRunDebugger").RunDebuggerState;
    const owner = target("course");
    const run: RunRef = { id: "course-client-run", build: {
        uri: root.toString() + "BeaconCourse.app", format: "unreal.game.archive", identity: "course-package", target: owner,
    }, destinationId: "desktop-packaged", role: "client", processId: "89124" };
    const seen: State[] = [];
    const tracker = trackRunDebugger(run, "reviewed-course-session", next => seen.push(next));
    tracker.onWillStartSession?.();
    tracker.onDidSendMessage?.({ type: "event", event: "stopped", body: { reason: "breakpoint" } });
    tracker.onWillReceiveMessage?.({ type: "request", command: "stackTrace", seq: 4 });
    tracker.onDidSendMessage?.({ type: "event", event: "continued" });
    tracker.onDidSendMessage?.({ type: "response", command: "stackTrace", request_seq: 4, success: true,
        body: { stackFrames: [{ name: "Old frame", line: 12 }] } });
    assert.equal(seen.at(-1)?.frame, undefined);
    tracker.onDidSendMessage?.({ type: "event", event: "stopped", body: { reason: "step" } });
    tracker.onWillReceiveMessage?.({ type: "request", command: "stackTrace", seq: 5 });
    tracker.onDidSendMessage?.({ type: "response", command: "stackTrace", request_seq: 5, success: true,
        body: { stackFrames: [{ name: "moveBeacon", line: 16, source: { path: "Beacon.cpp", origin: "Native source" } }] } });
    tracker.onDidSendMessage?.({ type: "event", event: "output", body: { output: "Review <Beacon>" } });
    tracker.onDidSendMessage?.({ type: "event", event: "output", body: { data: {
        type: "sarga.debug.access", mode: "Observation", reason: "Stepping is unavailable for this role.",
    } } });
    const output = renderRunDebugger(seen.at(-1));
    assert.match(output, /Paused · step/u);
    assert.match(output, /client · desktop-packaged · course-package/u);
    assert.match(output, /Native source · moveBeacon · Beacon.cpp:16/u);
    assert.match(output, /Review &lt;Beacon&gt;/u);
    assert.match(output, /Observation · Stepping is unavailable for this role/u);
    assert.match(output, /data-action="debug-detach"/u);
    assert.deepEqual(seen.at(-1)?.run, run);
    tracker.onExit?.(0, undefined);
    tracker.onDidSendMessage?.({ type: "event", event: "stopped", body: { reason: "previous run" } });
    assert.equal(seen.at(-1)?.state, "Disconnected");
    assert.doesNotMatch(renderRunDebugger(seen.at(-1)), /debug-detach|previous run/u);
});

test("shows the selected game role checkpoint and reopens its recorded capture", async () => {
    const { VsCodeDebugEvidence } = require("../src/VsCodeDebugEvidence") as typeof import("../src/VsCodeDebugEvidence");
    const owner = target("course");
    const run: RunRef = { id: "course-client-run", build: {
        uri: root.toString() + "BeaconCourse.app", format: "unreal.game.archive", identity: "course-package", target: owner,
    }, destinationId: "desktop-packaged", role: "client", processId: "89124" };
    const trace = { id: "trace", state: "supported", prerequisites: [] };
    const receipt = { ...run.build, uri: root.toString() + "course-trace.json", format: "sarga-runtime-trace", receiptId: "course-client-21" };
    const checkpoint = { run, mode: "live", availability: "live", world: "/Game/BeaconCourse", revision: "client-21",
        sequence: 21, gameRecords: [{ topic: "visual", ordinal: 1, entity: "CourseCamera", values: { active: "true" } }],
        captureOptions: [trace] };
    const evidence = new VsCodeDebugEvidence({
        read: async (selected, saved) => {
            assert.deepEqual(selected, run);
            if (saved) {
                assert.deepEqual(saved, receipt);
                return { ...checkpoint, mode: "recorded", availability: "retained" };
            }
            return checkpoint;
        },
        capture: async (selected, observation, option) => {
            assert.deepEqual(selected, run);
            assert.deepEqual(observation, checkpoint);
            assert.deepEqual(option, trace);
            return { run, kind: trace.id, artefact: receipt, observationSequence: checkpoint.sequence };
        },
        open: async () => { throw new Error("A trace reopens through its recorded checkpoint."); },
    });
    const render = () => {};
    evidence.accept({ run, session: "course-client-debug", state: "Paused", logs: [] }, render);
    await evidence.select("gameplay", render);
    assert.match(evidence.render(), /Paused · live · client · \/Game\/BeaconCourse/u);
    assert.match(evidence.render(), /CourseCamera[\s\S]*active/u);
    await evidence.select("capture:0", render);
    await evidence.select("runtime-receipt:0", render);
    assert.match(evidence.render(), /Recorded · recorded · client/u);
    assert.doesNotMatch(evidence.render(), /data-action="capture:0"/u);
});

test("projects exact shared Run stages and clears a removed stage selection", async () => {
    const { VsCodeRunProgress } = require("../src/VsCodeRunProgress") as typeof import("../src/VsCodeRunProgress");
    const panel = new VsCodeRunProgress(undefined, "Run");
    const scope = { root: root.toString(), sdkRevision: "sdk-r9" };
    const prepare = { id: "prepare", label: "Prepare materials", owner: "sarga", dependencies: [], aggregate: false };
    const render = { id: "render", label: "Render ring", owner: "blender", dependencies: [prepare.id], aggregate: false };
    const graph = { scope, runId: "139cb9d1-d466-460c-b1aa-da4d978e9a1f", lastSequence: 4, stages: [
        { declaration: prepare, update: { state: "completed", elapsedMillis: 125 } },
        { declaration: render, update: { state: "blocked", elapsedMillis: 0, detail: "Waiting for review",
            progress: { completed: 0, total: 3, unit: "frames" } } },
    ] };
    panel.showShared(graph);
    await panel.select("step:1", () => {});
    assert.match(panel.render(), /<h3>render<\/h3>[\s\S]*Waiting for review\n0 of 3 frames/u);
    assert.match(panel.render(), /Blocked/u);
    panel.showShared({ ...graph, lastSequence: 5, stages: [graph.stages[0]] });
    assert.doesNotMatch(panel.render(), /Render ring|Waiting for review|<h3>render/u);
    assert.match(panel.render(), /Prepare materials/u);
});

test("keeps live SDK status with the Run operation that reported it", () => {
    const { VsCodeRunProgress } = require("../src/VsCodeRunProgress") as typeof import("../src/VsCodeRunProgress");
    const panel = new VsCodeRunProgress(undefined, "Run");
    const first = { operationId: "reviewed-band", sequence: 1, stage: "run", phase: OperationPhase.Running,
        outputs: [], diagnostics: [], detail: "Prepare :band <reviewed>" };
    panel.report(first);
    panel.report({ ...first, operationId: "another-band", sequence: 2, detail: "Other invocation" });
    panel.report({ ...first, detail: "Duplicate event" });
    panel.report({ ...first, sequence: 2, detail: "Reuse :band" });
    panel.report({ ...first, sequence: 3, phase: OperationPhase.Completed, detail: undefined });
    const output = panel.render();
    assert.match(output, /aria-label="Run progress"/u);
    assert.match(output, /Prepare :band &lt;reviewed&gt;\nReuse :band/u);
    assert.match(output, /Completed/u);
    assert.doesNotMatch(output, /Other invocation|Duplicate event/u);
});

test("keeps the selected SDK pipeline node and its exact verified receipt in Run", async () => {
    const { VsCodeRunProgress } = require("../src/VsCodeRunProgress") as typeof import("../src/VsCodeRunProgress");
    const opened: ArtefactRef[] = [];
    const panel = new VsCodeRunProgress(async (ref, action) => {
        if (action) opened.push(ref);
        return [{ id: "results.open", title: "Open Result" }];
    }, "Run");
    const owner = target("lotus-ring");
    const band = { target: owner, uri: root.toString() + "band.blend", receiptId: "band-receipt",
        format: "sarga.blender.workspace-blend", identity: "b".repeat(64) };
    const diamond = { ...band, uri: root.toString() + "diamond.blend", receiptId: "diamond-receipt", identity: "d".repeat(64) };
    const graph = {
        revision: "approved-lotus-assembly", resolved: true, handoffs: [], diagnostics: [],
        nodes: ["band", "diamond", "ring"].map(id => ({ id, label: id, inputTypes: {}, outputTypes: {} })),
        dependencies: { diamond: [], band: [], ring: ["band", "diamond"] },
    };
    const update: OperationProgress<import("../src/CreativeProtocol").PipelineRun> = {
        operationId: "lotus-run", sequence: 1, stage: "band", phase: OperationPhase.Reused, outputs: [],
        diagnostics: [{ code: "REUSED", severity: "info", message: "Current Band", logReferences: ["band.log"] }],
        snapshot: { graph, states: { band: "reused", ring: "running" }, stageReceipts: { band: [band], diamond: [diamond] },
            evidence: [band, diamond], diagnostics: [] },
    };
    panel.reportPipeline(update);
    await panel.select("step:0", () => {});
    await panel.select("logs", () => {});
    assert.match(panel.render(), /band\.log/u);
    await panel.select("details", () => {});
    const action = panel.render().match(/data-action="(result:[^"]+)"/u)?.[1];
    assert.ok(action);
    await panel.select(action, () => {});
    await panel.select("result-action:0", () => {});
    panel.reportPipeline({ ...update, sequence: 2, stage: "ring", phase: OperationPhase.Completed });
    const output = panel.render();
    assert.deepEqual(opened, [band]);
    assert.match(output, /Depends on band, diamond/u);
    assert.match(output, /band-receipt|band\.log/u);
    assert.doesNotMatch(output, /diamond-receipt/u);
    assert.match(output, /data-action="step:0" aria-pressed="true"/u);
});

test("keeps a completed run with only a log in its own empty Run Results", async () => {
    const { VsCodeRunProgress } = require("../src/VsCodeRunProgress") as typeof import("../src/VsCodeRunProgress");
    const first = new VsCodeRunProgress(undefined, "Run");
    const second = new VsCodeRunProgress(undefined, "Run");
    const log: ArtefactRef = { target: target("course"), format: "log", uri: root.toString() + "client.log", identity: "log-digest" };
    first.completeOutputs([log], undefined, "beacon-client");
    second.completeOutputs([], undefined, "beacon-editor");
    await first.select("results", () => {});
    assert.match(first.render(), /Artefacts from this run/u);
    assert.match(first.render(), /No artefacts for this run/u);
    assert.match(first.render(), /beacon-client/u);
    assert.doesNotMatch(first.render(), /client\.log|beacon-editor/u);
    assert.doesNotMatch(second.render(), /beacon-client/u);
    await first.select("logs", () => {});
    assert.match(first.render(), /client\.log/u);
    assert.doesNotMatch(first.render(), /No artefacts for this run/u);
});

test("shows the selected producer's exact saved and stale artefacts", async () => {
    const { showSavedArtefacts } = require("../src/VsCodeSavedArtefactView") as typeof import("../src/VsCodeSavedArtefactView");
    const opened: ArtefactRef[] = [];
    const ref = { target: target("lotus-ring"), uri: Utils.joinPath(URI.parse(root.toString()), "studio.blend").toString(),
        format: "sarga.blender.workspace-blend", identity: "b".repeat(64), receiptId: "studio-r9" };
    const previous = { ...ref, uri: ref.uri.replace("studio.blend", "old-studio.blend"), receiptId: "studio-r8" };
    const capture = async (result: ArtefactRef) => { opened.push(result); };
    showSavedArtefacts("Studio", [{ ref, metadata: { stageId: "studio", toolchainId: "blender", availability: "current" } },
        { ref: previous, metadata: { stageId: "studio", toolchainId: "blender", availability: "replaced" } }], capture);
    const persisted = webviewTabs().find(panel => panel.label === "View Artefacts");
    assert.ok(persisted);
    assert.match(String(persisted.evaluate("document.body.textContent")), /studio-r9/u);
    assert.match(String(persisted.evaluate("document.body.textContent")), /replaced/u);
    assert.match(String(persisted.evaluate("document.body.textContent")), /studio\.blend/u);
    assert.equal(persisted.evaluate("document.querySelectorAll('button').length"), 1);
    persisted.evaluate("document.querySelector('[data-row=\"0\"]').click()");
    assert.deepEqual(opened, [ref]);
    persisted.dispose();

    showSavedArtefacts("Unrendered", [], capture);
    await assertWebview(local, "View Artefacts", "document.querySelector('h2').textContent === 'No artefacts yet'");
});

test("opens only the exact receipt action from the artefact right-click menu", async () => {
    const { showSavedArtefacts } = require("../src/VsCodeSavedArtefactView") as typeof import("../src/VsCodeSavedArtefactView");
    const workspace = target("lotus-ring");
    const scene = { target: workspace, uri: root.toString() + "studio.blend", format: "sarga.blender.workspace-blend",
        receiptId: "studio-blend", identity: "b".repeat(64) };
    const image = { ...scene, uri: root.toString() + "studio.png", format: "png", receiptId: "studio-png" };
    const opened: string[] = [];
    showSavedArtefacts("Studio", [scene, image].map(ref => ({ ref, metadata: { availability: "current" } })),
        async () => { throw new Error("Open an explicit action."); },
        async (ref, action) => {
            if (action) opened.push(ref.receiptId + ":" + action);
            return ref === scene
                ? [{ id: "results.open-blender", title: "Open in Blender", problem: "The tool profile needs admission." }]
                : [{ id: "results.preview", title: "Preview" }];
        });
    const pane = webviewTabs().find(panel => panel.label === "View Artefacts");
    assert.ok(pane);
    pane.evaluate(`document.querySelector("summary").dispatchEvent(new MouseEvent("contextmenu", { bubbles: true }))`);
    await assertWebview(local, "View Artefacts",
        'document.querySelector("menu button")?.disabled && document.querySelector("menu button").title.includes("needs admission")');
    pane.evaluate(`document.querySelectorAll("summary")[1].dispatchEvent(new MouseEvent("contextmenu", { bubbles: true }))`);
    await assertWebview(local, "View Artefacts", 'document.querySelector("menu button")?.textContent === "Preview"');
    pane.evaluate(`document.querySelector("menu button").click()`);
    assert.deepEqual(opened, ["studio-png:results.preview"]);
});

test("forwards run, role, Stop and reviewed attach to the native adapter", () => verifyRunDebugHandoff(context, root, local));
// The installed SDK has no scoped native package action for the Beacon Run fixture.
test("reviews the exact SDK package in Build and requires fresh approval after a stale selection", async () => {
    const owner = target("course");
    const client: BuildAction = {
        id: "unreal-package-course", variant: "development", roles: ["client"], platform: "Mac",
        architecture: "arm64", profile: "desktop", toolchain: "unreal", inputRevision: "old-review",
        stages: ["cook", "stage", "package"], prerequisites: [], selectionFingerprint: "old-selection",
        native: { engine: "unreal", engineBaseline: "unreal-5.8.4", role: "client",
            toolchainRevision: "desktop-12", entryIds: [":course-play"], inputIds: [] },
    };
    const android: BuildAction = { ...client, platform: "Android", profile: "mobile", selectionFingerprint: "mobile-selection",
        prerequisites: [{ severity: "error", code: "UNREAL_ANDROID_TOOLCHAIN_REQUIRED", message: "Register the Android toolchain." }] };
    const fresh: BuildAction = { ...client, inputRevision: "current-review", selectionFingerprint: "current-selection" };
    const packageReceipt: ArtefactRef = { target: owner, uri: root.toString() + "build/Course",
        format: "unreal.game.archive", receiptId: "course-package", identity: "e".repeat(64) };
    const submitted: BuildRequest[] = [];
    const resultActions: string[] = [];
    let loads = 0;
    const views = new ReadOnlyViews();
    const log = editor.window.createOutputChannel() as unknown as vscode.LogOutputChannel;
    const main = new VsCodeRunDebugViews(context, {
        command: () => { throw new Error("No global command should be registered by the build view."); },
        async read<T>(method: string, input: unknown): Promise<T> {
            if (method === "sarga/build/actions") {
                assert.deepEqual(input, owner);
                return (++loads === 1 ? [client, android] : [fresh, android]) as T;
            }
            assert.equal(method, "sarga/build/validate");
            const request = input as BuildRequest;
            assert.equal(request.grant.selectionFingerprint, request.declaredAction?.selectionFingerprint);
            if (request.declaredAction?.inputRevision === client.inputRevision) {
                throw new Error("sdk.build-selection-stale: The SDK inputs changed.");
            }
            assert.deepEqual(request.declaredAction, fresh);
            return [] as T;
        },
        async run<T>(method: string, input: unknown, _title: string, observe?: (event: OperationProgress<T>) => void): Promise<T> {
            assert.equal(method, "sarga/build/start");
            const request = input as BuildRequest;
            assert.deepEqual(request.declaredAction, fresh);
            submitted.push(request);
            observe?.({ operationId: "sdk-package", sequence: 1, stage: "compilation/compile",
                phase: OperationPhase.Reused, diagnostics: [{ code: "REUSED", severity: "info", message: "Current binary",
                    logReferences: ["compile.log"] }], outputs: [] });
            observe?.({ operationId: "sdk-package", sequence: 2, stage: "game/package",
                phase: OperationPhase.Completed, diagnostics: [], outputs: [packageReceipt] });
            const output: BuildOutput = { request, primary: { ...packageReceipt }, produced: [packageReceipt], reused: false };
            return output as T;
        },
    }, log, views, undefined, async (ref, action) => {
        assert.deepEqual(ref, packageReceipt);
        if (action) resultActions.push(action);
        return [{ id: "run.saved-build", title: "Run Saved Build" }];
    });
    const selectPlatform = (platform: string) => `(() => {
        const select = Array.from(document.querySelectorAll("label")).find(label => label.textContent.startsWith("Platform")).querySelector("select");
        select.value = Array.from(select.options).find(option => option.textContent === ${JSON.stringify(platform)}).value;
        select.dispatchEvent(new Event("change", { bubbles: true }));
    })()`;
    try {
        await main.gameBuild(owner, "Course", ":course-play");
        const form = webviewTabs().find(panel => panel.label === "Sarga Run");
        assert.ok(form);
        form.evaluate(selectPlatform("Android"));
        assert.equal(form.evaluate('document.querySelector("button[data-action=build]").disabled'), true);
        assert.match(String(form.evaluate('document.querySelector("[role=status]").textContent')), /Register the Android toolchain/u);
        form.evaluate(selectPlatform("Mac"));
        form.evaluate('document.querySelector("button[data-action=build]").click()');
        await chooseDialogButton(local, "Build the selected SDK action?", "Approve");
        await assertWebview(local, "Sarga Run", 'document.body.textContent.includes("current-review")');
        assert.equal(submitted.length, 0);
        form.evaluate('document.querySelector("button[data-action=build]").click()');
        await chooseDialogButton(local, "Build the selected SDK action?", "Approve");
        await assertWebview(local, "Sarga Run", 'document.body.textContent.includes("course-package") && document.body.textContent.includes("Primary")');
        assert.equal(submitted.length, 1);
        assert.equal(submitted[0].role, "client");
        assert.equal(submitted[0].platform, "Mac");
        assert.match(String(form.evaluate('document.querySelector(".run-graph").textContent')), /compile.*Reused/su);
        form.evaluate(`document.querySelector('[data-action="step:0"]').click()`);
        assert.match(String(form.evaluate('document.querySelector(".run-step").textContent')), /compile\.log/u);
        assert.equal(form.evaluate('document.querySelector(".run-step").textContent.includes("course-package")'), false);
        form.evaluate(`document.querySelector('[data-action="step:1"]').click()`);
        assert.equal(form.evaluate('document.querySelector(".run-step").textContent.includes("compile.log")'), false);
        form.evaluate(`document.querySelector('[data-action^="result:"]').click()`);
        await assertWebview(local, "Sarga Run", `document.querySelector('[data-action="result-action:0"]')?.textContent === "Run Saved Build"`);
        assert.equal(form.evaluate('document.querySelector(".run-step").textContent.includes("Review Delivery")'), false);
        form.evaluate(`document.querySelector('[data-action="result-action:0"]').click()`);
        assert.deepEqual(resultActions, ["run.saved-build"]);
    } finally {
        views.dispose();
        log.dispose();
    }
});
test("checks contextual test admission, retry rejection and saved comparison", () => verifyTestAdmission(root, local));
test("reviews the exact package receipt and preserves delivery diagnostics", () => verifyDeliveryReviews(context, root, local));
test("keeps evidence links local and selects only the requested source and stages", async () => {
    await verifyEvidenceLinks(context, root);
    await verifyScopedResults(root, local);
});
test("keeps producing ranges and approval grants tied to the current source and workspace trust", async () => {
    const ref = target("course");
    const sourceFile = Utils.joinPath(URI.file(directory), "Lighting.sarga");
    const text = "val lighting = 12\n";
    await writeFile(sourceFile.fsPath, text);
    const contentDigest = createHash("sha256").update(text).digest("hex");
    const source = { uri: sourceFile.toString(), contentDigest, range: { start: 4, end: 12 } };
    const views = new ReadOnlyViews();
    const inStream = new PassThrough();
    const out = new PassThrough();
    const client = createMessageConnection(inStream, out);
    const errors: string[] = [];
    const output = { ...editor.window.createOutputChannel(), error: (message: string) => errors.push(message) } as unknown as vscode.LogOutputChannel;
    const requests = new SargaRequests(client, output);
    const binding = requests.command("sarga.actions", async mode => {
        if (mode === "cancel") throw new editor.CancellationError();
        if (mode === "malformed") throw "The SDK closed while reading its action catalogue.";
        throw new Error("The selected Sarga action is unavailable.");
    });
    try {
        await assert.rejects(views.openSource("file://untrusted-host/share/Lighting.sarga", source), /local producing source/u);
        await views.openSource(source.uri, source);
        const document = editor.window.activeTextEditor?.document;
        const selection = editor.window.activeTextEditor?.selection;
        assert.ok(document && selection);
        assert.equal(document.getText(selection), "lighting");
        await views.openSource(source.uri, { ...source, contentDigest: "older-published-revision" });
        assert.ok(editor.window.activeTextEditor?.selection.isEmpty);
        await assertWorkbenchNotification(local, "recorded producing range belongs to an earlier revision");
        document.apply([new editor.TextEdit(new editor.Range(0, 0, 0, 0), "// active edit\n")]);
        await views.openSource(source.uri, source);
        assert.ok(editor.window.activeTextEditor?.selection.isEmpty);
        assert.ok(document.getText().startsWith("// active edit"));

        const approve = reviewGrant(ref.workspace, "gradle.import", ref.graphFingerprint, "Review the selected project", sourceFile.fsPath);
        await assertDialog(local, "Review the selected project", sourceFile.fsPath);
        editor.workspace.isTrusted = false;
        await chooseDialogButton(local, "Review the selected project", "Approve");
        assert.equal(await approve, undefined);
        editor.workspace.isTrusted = true;
        await editor.commands.executeCommand("sarga.actions", "cancel");
        assert.deepEqual(errors, []);
        await editor.commands.executeCommand("sarga.actions", "malformed");
        await editor.commands.executeCommand("sarga.actions", "unavailable");
        assert.deepEqual(errors, [
            "The SDK closed while reading its action catalogue.",
            "The selected Sarga action is unavailable.",
        ]);
        await assertWorkbenchNotification(local, errors[0]);
        await assertWorkbenchNotification(local, errors[1]);
    } finally {
        binding.dispose();
        views.dispose();
        client.dispose();
        inStream.destroy();
        out.destroy();
    }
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
        assert.deepEqual(received, ["review-7"]);
        cancellation.cancel();
        await refusal;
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
    await assert.rejects(review(), /Review this target again after Gradle preparation/u);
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

test("rejects a changed direct action choice before dispatch", async () => {
    const ref = target("course");
    const resource = URI.file(join(directory, "Clicked.sarga")).toString();
    const projects = new Emitter<ProjectChange>();
    const selections: ActionContextSelection[] = [];
    let dispatched = false;
    let read = 0;
    const actions = new VsCodeContextualActions({
        projectFor: async () => ({ root: ref.workspace.root, project: project(ref), diagnostics: [], needsImport: false }),
        onProjectChanged: projects.event,
    }, {
        async read<T>(method: string, value: unknown): Promise<T> {
            assert.equal(method, "sarga/actions/context");
            selections.push(value as ActionContextSelection);
            const label = ++read === 1 ? "Published target" : "Changed target";
            return { scope: { workspace: ref.workspace }, actions: [{ id: "build.target", label: "Build",
                candidates: [{ label, target: ref, requiresGradlePreparation: false }] }] } as T;
        },
    }, new Map([["build.target", async () => { dispatched = true; }]]),
        { prepare: async invocation => invocation });
    try {
        const selection = { workspace: ref.workspace, subject: { resource } };
        await actions.openSelection(selection, "build.target");
        await assertWorkbenchNotification(local, "The Sarga selection changed.");
        assert.equal(dispatched, false);
        assert.deepEqual(selections, [selection, selection]);
    } finally {
        actions.dispose();
        projects.dispose();
    }
});

test("keeps native Run and Debug entries scoped and rechecks saved launch settings", async () => {
    const ref = target("course");
    const text = "fun beacon() = 1\n";
    const uri = Utils.joinPath(URI.file(directory), "Beacon.sarga");
    const other = Utils.joinPath(URI.file(directory), "OtherStudio");
    await mkdir(other.fsPath);
    await writeFile(uri.fsPath, text);
    const doc = await editor.workspace.openTextDocument(uri);
    await editor.window.showTextDocument(doc);
    const [studio] = editor.workspace.workspaceFolders as unknown as vscode.WorkspaceFolder[];
    const build: BuildAction = {
        id: "unreal-package-course", variant: "development", roles: ["editor"], platform: "macos", architecture: "arm64",
        profile: "desktop", toolchain: "verified-unreal-editor", inputRevision: "beacon-1", stages: ["package"], prerequisites: [],
        selectionFingerprint: "beacon-package-review",
    };
    const destination: RunDestination = {
        id: "desktop-packaged", kind: "native", platform: "macos", architecture: "arm64", version: "5.8",
        capabilities: { revision: "desktop-12", available: ["run", "debug"], unavailable: {} },
        launchFormats: ["sarga.artifact.uri"], readiness: [], acceptsArguments: true, prerequisites: [],
    };
    const entry = { label: "Beacon", target: ref, entryId: ":beacon", role: "editor", buildAction: build, requiresGradlePreparation: false };
    let catalogue: readonly ContextualAction[] = [
        { id: "game.run", label: "Run Game", candidates: [entry] },
        { id: "game.debug", label: "Debug Game", candidates: [entry] },
    ];
    let selectedDestination = destination;
    let selectedAction = build;
    let debugStartup: "debug.attach" | undefined = "debug.attach";
    let prepared = true;
    let sourceAvailable = true;
    let targetAvailable = true;
    let cancelRead = false;
    const cancellation = new CancellationTokenSource();
    const launches: { destination: string; debug: boolean; args: readonly string[]; startup?: string }[] = [];
    const requests: ActionContextSelection[] = [];
    const approvedNative = { type: "sarga", request: "attach", name: "Reviewed DAP request", sargaApproval: "approved" };
    const settings = new VsCodeRunConfigurations(context.workspaceState, {
        command: (name, callback) => editor.commands.registerCommand(name, callback),
        async read<T>(method: string, value: unknown): Promise<T> {
            assert.equal(method, "sarga/actions/context");
            requests.push(value as ActionContextSelection);
            if (cancelRead) cancellation.cancel();
            return { scope: { workspace: ref.workspace }, actions: catalogue } as T;
        },
    }, {
        projectFor: async resource => resource.fsPath === other.fsPath || (!sourceAvailable && resource.fsPath === uri.fsPath)
            ? undefined
            : { root: ref.workspace.root, project: project(ref, targetAvailable ? [info(ref)] : []), diagnostics: [], needsImport: false },
    }, { prepare: async invocation => prepared ? invocation : undefined }, {
        async prepareEntry(invocation, _debug, preferences) {
            if (preferences?.destinationId) assert.equal(preferences.destinationId, destination.id);
            return { invocation, target: ref, inputs: { entry: ":beacon", role: "editor" }, destination: selectedDestination, action: selectedAction };
        },
        async launchEntry(launch, debug, args = [], startup) {
            launches.push({ destination: launch.destination.id, debug, args, startup });
        },
        reviewedDebugConfiguration: configuration => configuration === approvedNative ? approvedNative : undefined,
        pickDebugStartup: async () => debugStartup ? { label: "Attach after startup", action: debugStartup } : undefined,
    });
    const bindings = settings.bind();
    const execute = (command: string) => {
        const operation = editor.commands.executeCommand(command);
        void operation.catch(() => {});
        return operation;
    };
    const label = "Debug :beacon · : · course · development · editor · macos / arm64 / desktop";
    try {
        const base = { type: "sarga", request: "launch", name: "Native Sarga" };
        editor.workspace.isTrusted = false;
        assert.deepEqual(await settings.provideDebugConfigurations(studio), []);
        assert.equal(settings.resolveDebugConfiguration(studio, base), undefined);
        assert.equal(editor.registeredCommand("sarga.debugEntry"), false);
        editor.workspace.isTrusted = true;
        assert.equal(settings.resolveDebugConfiguration(studio, approvedNative), approvedNative);
        assert.equal(settings.resolveDebugConfiguration(studio, { ...approvedNative }), undefined);
        await assertWorkbenchNotification(local, "Start debugging from a reviewed Sarga Run and Debug selection");
        assert.equal(settings.resolveDebugConfiguration(studio, { ...base, sargaSavedConfiguration: "not-saved" }), undefined);
        await assertWorkbenchNotification(local, "in its owning workspace");
        await execute("sarga.runSavedConfiguration");
        await assertWorkbenchNotification(local, "Save a Sarga run configuration to see it here");
        cancelRead = true;
        assert.deepEqual(await settings.provideDebugConfigurations(studio, cancellation.token), []);
        cancelRead = false;
        assert.equal(settings.resolveDebugConfiguration(studio, base, cancellation.token), undefined);
        const offered = (await settings.provideDebugConfigurations(studio)).find(configuration => configuration.name === label);
        assert.ok(offered);
        assert.equal(settings.resolveDebugConfiguration(studio, { ...offered, noDebug: true }), undefined);
        await fillInputBox(local, "Sarga Launch Arguments", '{"invalid":true}');
        await assertInputValidation(local, "Sarga Launch Arguments", "Enter a JSON array of strings.");
        await dismissQuickInput(local, "Sarga Launch Arguments");
        assert.equal(launches.length, 0);

        assert.equal(settings.resolveDebugConfiguration(studio, offered), undefined);
        await fillInputBox(local, "Sarga Launch Arguments", '["-SaveDir=Beacon Saves"]');
        await acceptPrompt();
        await until(() => launches.length === 1 ? true : undefined, "native debug launch");
        assert.deepEqual(launches[0], { debug: true, destination: destination.id, args: ["-SaveDir=Beacon Saves"], startup: undefined });

        selectedDestination = { ...destination, acceptsArguments: false };
        debugStartup = undefined;
        const noStartup = execute("sarga.saveRunConfiguration");
        await chooseQuickPickItem(local, "Sarga Run and Debug Entry", label);
        await noStartup;
        assert.deepEqual(context.workspaceState.get("sarga.savedRunConfigurations", []), []);
        debugStartup = "debug.attach";
        selectedDestination = destination;
        const save = async (choice?: "Replace" | "Cancel") => {
            const command = execute("sarga.saveRunConfiguration");
            await chooseQuickPickItem(local, "Sarga Run and Debug Entry", label);
            await fillInputBox(local, "Sarga Launch Arguments", '["-log"]');
            await acceptPrompt();
            await fillInputBox(local, "Save Sarga Run Configuration", " Evening Beacon ");
            await acceptPrompt();
            if (choice) await chooseDialogButton(local, "Replace Sarga configuration “Evening Beacon”?", choice);
            await command;
        };
        await save();
        const [record] = context.workspaceState.get<readonly SavedRunConfiguration[]>("sarga.savedRunConfigurations", []);
        assert.equal(record.name, "Evening Beacon");
        assert.equal(record.debugStartup, "debug.attach");
        await save("Cancel");
        assert.deepEqual(context.workspaceState.get("sarga.savedRunConfigurations", []), [record]);
        await save("Replace");
        const [replacement] = context.workspaceState.get<readonly SavedRunConfiguration[]>("sarga.savedRunConfigurations", []);
        assert.equal(replacement.id, record.id);

        const saved = (await settings.provideDebugConfigurations(studio)).find(configuration => configuration.name === record.name);
        assert.ok(saved);
        assert.equal(settings.resolveDebugConfiguration(studio, saved), undefined);
        await until(() => launches.length === 2 ? true : undefined, "saved debug launch");
        assert.deepEqual(launches[1], { debug: true, destination: destination.id, args: ["-log"], startup: "debug.attach" });
        const reopen = async (message: RegExp) => {
            const command = assert.rejects(execute("sarga.runSavedConfiguration"), message);
            await chooseQuickPickItem(local, "Saved Sarga Run Configurations", "Evening Beacon");
            await command;
        };
        selectedDestination = { ...destination, acceptsArguments: false };
        await reopen(/no longer accepts the saved launch arguments/u);
        selectedDestination = destination;
        selectedAction = { ...build, variant: "shipping" };
        await reopen(/saved build action or variant is no longer available/u);
        selectedAction = build;
        targetAvailable = false;
        await reopen(/saved Sarga target is no longer available/u);
        targetAvailable = true;
        sourceAvailable = false;
        await reopen(/authored entry no longer belongs/u);
        sourceAvailable = true;
        catalogue = [];
        await reopen(/could not identify the same eligible entry/u);
        assert.equal(editor.registeredCommand("sarga.runEntry"), false);
        catalogue = [
            { id: "game.run", label: "Run Game", candidates: [entry] },
            { id: "game.debug", label: "Debug Game", candidates: [entry] },
        ];
        prepared = false;
        assert.equal(editor.registeredCommand("sarga.debugEntry"), false);
        const unprepared = execute("sarga.runSavedConfiguration");
        await chooseQuickPickItem(local, "Saved Sarga Run Configurations", "Evening Beacon");
        await unprepared;
        prepared = true;
        assert.equal(launches.length, 2);

        doc.apply([new editor.TextEdit(new editor.Range(0, 0, 0, 0), "// in progress\n")]);
        await reopen(/Save the Sarga source before running/u);
        await editor.commands.executeCommand("workbench.action.closeActiveEditor");
        await writeFile(uri.fsPath, "fun otherBeacon() = 0\n");
        await reopen(/authored selection changed/u);
        const earlier = await editor.workspace.openTextDocument(uri);
        await editor.window.showTextDocument(earlier);
        await editor.commands.executeCommand("workbench.action.closeActiveEditor");
        await writeFile(uri.fsPath, text);
        assert.equal(settings.resolveDebugConfiguration(studio, offered), undefined);
        await assertWorkbenchNotification(local, "temporary Sarga entry expired");
        const [savedWithoutEditor, targetEntry] = await settings.provideDebugConfigurations(studio);
        assert.equal(savedWithoutEditor.name, record.name);
        assert.ok(targetEntry);
        assert.deepEqual(requests.at(-1)?.subject, { target: ref });
        selectedDestination = { ...destination, acceptsArguments: false };
        assert.equal(settings.resolveDebugConfiguration(studio, { ...base, noDebug: true }), undefined);
        await assertWorkbenchNotification(local, "Select a build item in the Sarga view to run or debug.");
        assert.equal(launches.length, 2);
        assert.equal(settings.resolveDebugConfiguration(studio, { ...targetEntry, noDebug: true }), undefined);
        await until(() => launches.length === 3 ? true : undefined, "explicit native Run configuration");
        assert.deepEqual(launches[2], { debug: false, destination: destination.id, args: [], startup: undefined });
        editor.setFolders([other, URI.file(directory)]);
        assert.equal(editor.registeredCommand("sarga.runEntry"), false);
        assert.equal(launches.length, 3);
        editor.setFolders([other]);
        const [otherFolder] = editor.workspace.workspaceFolders as unknown as vscode.WorkspaceFolder[];
        assert.deepEqual(await settings.provideDebugConfigurations(otherFolder), []);
        assert.equal(settings.resolveDebugConfiguration(otherFolder, targetEntry), undefined);
        await reopen(/Open the workspace that owns this Sarga configuration/u);
        assert.equal(launches.length, 3);
    } finally {
        bindings.forEach(item => item.dispose());
        cancellation.dispose();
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

test("dispatches native source commands and rejects an edit when its review loses the source revision", async () => {
    const ref = target("course");
    const uri = Utils.joinPath(URI.file(directory), "Lighting.sarga");
    const text = "import java.io.File\nval beacon = 1\n";
    await writeFile(uri.fsPath, text);
    const document = await editor.workspace.openTextDocument(uri);
    await editor.window.showTextDocument(document);
    const edit = { documentChanges: [{ textDocument: { uri: uri.toString(), version: document.version },
        edits: [{ range: { start: { line: 0, character: 0 }, end: { line: 1, character: 0 } }, newText: "" }] }] };
    const rejected = { code: "SARGA_CONTEXT_STALE", severity: "error", message: "The active target revision has changed." };
    const modes = new Map([
        ["definition", "editor.action.revealDefinition"], ["references", "editor.action.goToReferences"],
        ["call-hierarchy", "editor.showCallHierarchy"], ["formatDocument", "editor.action.formatDocument"],
        ["formatSelection", "editor.action.formatSelection"],
    ]);
    const native: string[] = [];
    const bindings = [...modes.values()].map(name => editor.commands.registerCommand(name, () => { native.push(name); }));
    let responses: unknown[] = [];
    let read = 0;
    const requests = new VsCodeSourceActions({
        async read<T>(method: string, value: unknown): Promise<T> {
            assert.ok(["sarga/authoring/editContext", "sarga/authoring/editPreview"].includes(method));
            const input = value as { uri: string; version: number; target: TargetRef };
            assert.equal(input.uri, uri.toString());
            assert.equal(input.version, document.version);
            assert.deepEqual(input.target, ref);
            assert.notEqual(responses.length, 0, "The action sent an unexpected SDK request.");
            read++;
            return responses.shift() as T;
        },
    }, { projectFor: async () => ({ root: ref.workspace.root, needsImport: false, diagnostics: [], project: project(ref) }) });
    const handlers = new Map(requests.handlers());
    const source = (end: number) => ({ uri: uri.toString(), version: document.version, range: { start: 0, end } });
    const invoke = async (id: string, end = 0, selected: TargetRef | null = ref) => handlers.get(id)!({
        selection: { subject: { source: source(end) }, workspace: ref.workspace }, scope: {},
        action: { id, label: id, candidates: [] },
        candidate: selected ? { target: selected, label: "Course", requiresGradlePreparation: false } : undefined,
    });
    const preview = { edit, diagnostics: [], revision: "preview-lighting-1" };
    try {
        await invoke("source.definition");
        await invoke("source.references");
        await invoke("source.call-hierarchy");
        await invoke("source.format");
        editor.selectRange(new editor.Range(0, 0, 0, 6));
        await assert.rejects(invoke("source.format"), /selected Sarga source changed/u);
        await invoke("source.format", 6);
        assert.deepEqual(native, [...modes.values()]);
        assert.equal(read, 0);

        await assert.rejects(invoke("source.organize-imports", 6, null), /Select the active Sarga target/u);
        responses = [{ edit, diagnostics: [rejected] }];
        await assert.rejects(invoke("source.organize-imports", 6), /SARGA_CONTEXT_STALE/u);
        responses = [{ ...preview, revision: undefined }];
        const missing = assert.rejects(invoke("source.organize-imports", 6), /selected Sarga source changed/u);
        await chooseDialogButton(local, "Review source.organize-imports", "Apply");
        await missing;
        responses = [preview, { ...preview, revision: "different-preview" }];
        const changed = assert.rejects(invoke("source.organize-imports", 6), /selected Sarga source changed/u);
        await chooseDialogButton(local, "Review source.organize-imports", "Apply");
        await changed;
        assert.equal(document.getText(), text);

        const cancelled = invoke("source.extract", 6);
        await dismissQuickInput(local, "Extract Sarga Declaration");
        await cancelled;
        const unnamed = invoke("source.extract", 6);
        await chooseQuickPickItem(local, "Extract Sarga Declaration", "Function");
        await fillInputBox(local, "Name the extracted function", "  ");
        await assertInputValidation(local, "Name the extracted function", "Enter a declaration name.");
        await dismissQuickInput(local, "Name the extracted function");
        await unnamed;
        responses = [{ candidates: [] }];
        await assert.rejects(invoke("source.inline", 6), /Select a Sarga symbol/u);
        responses = [{ symbol: { symbolId: "beacon" }, candidates: [] }];
        const noUsage = invoke("source.inline", 6);
        await dismissQuickInput(local, "Inline Sarga Symbol");
        await noUsage;
        responses = [{ candidates: [] }];
        await assert.rejects(invoke("source.generate-members", 6), /no members to generate/u);
        responses = [{ candidates: [{ kind: "generateMembers", label: "place Beacon", id: "place", symbolId: "First" },
            { kind: "generateMembers", label: "light Beacon", id: "light", symbolId: "Second" }] }];
        const mismatched = assert.rejects(invoke("source.generate-members", 6), /members of one Sarga type/u);
        await chooseQuickPickItem(local, "Generate Sarga Members", "place Beacon", true);
        await chooseQuickPickItem(local, "Generate Sarga Members", "light Beacon", true);
        await acceptPrompt();
        await mismatched;
        responses = [{ symbol: { symbolId: "beacon" }, candidates: [] }];
        await assert.rejects(invoke("source.move", 6), /Open a destination file/u);
        responses = [preview];
        const edited = assert.rejects(invoke("source.organize-imports", 6), /selected Sarga source changed/u);
        await assertDialog(local, "Review source.organize-imports", "import java.io.File");
        document.apply([new editor.TextEdit(new editor.Range(1, 0, 1, 0), "// a fresh unsaved edit\n")]);
        await chooseDialogButton(local, "Review source.organize-imports", "Apply");
        await edited;
        assert.match(document.getText(), /^import java\.io\.File/u);
        assert.equal(responses.length, 0);
    } finally { bindings.forEach(item => item.dispose()); }
});

test("pins the reviewed destination and retains process, log and cancellation identities", async () => {
    const ref = { ...target("course"), sdk: join(directory, "unavailable-sdk") };
    const scope = { workspace: ref.workspace };
    const problem = { code: "MISSING_PROFILE", message: "Verify the installed desktop toolchain", severity: "error" as const };
    const desktop: RunDestination = {
        id: "desktop-packaged", kind: "native", platform: "macos", architecture: "arm64", version: "5.8",
        capabilities: { revision: "desktop-12", available: ["run", "debug"], unavailable: {} },
        launchFormats: ["sarga.artifact.uri"], readiness: [], acceptsArguments: true, prerequisites: [],
    };
    const blocked = { ...desktop, id: "desktop-needs-setup", prerequisites: [problem] };
    const action: BuildAction = {
        id: "unreal-package-course", variant: "development", roles: ["editor", "server"], platform: "macos", architecture: "arm64",
        profile: "desktop", toolchain: "verified-unreal-editor", inputRevision: "beacon-1", stages: ["package"], prerequisites: [],
        selectionFingerprint: "beacon-review",
        native: { engine: "unreal", engineBaseline: "5.8.4", role: "editor", toolchainRevision: "verified-setup",
            entryIds: [":beacon"], inputIds: [] },
    };
    const candidate: ContextualActionCandidate = { label: "Course", target: ref, entryId: ":beacon", role: "editor", requiresGradlePreparation: false, buildAction: action };
    const selection = { workspace: ref.workspace, subject: { target: ref } };
    const choose = (id: string, value?: ContextualActionCandidate): ContextualActionInvocation => ({
        selection, scope, action: { id, label: id, candidates: value ? [value] : [] }, candidate: value,
    });
    const build: ArtefactRef = { target: ref, uri: Utils.joinPath(URI.file(directory), "Course.zip").toString(),
        identity: "course-archive-digest", receiptId: "course-package", format: "sarga.artifact.uri",
        launch: { entries: [":beacon"], roles: ["editor", "server"], variant: "development", profile: "desktop" } };
    const log: ArtefactRef = { ...build, uri: Utils.joinPath(URI.file(directory), "Course.log").toString(),
        identity: "course-run-log", receiptId: "course-log", format: "text/plain" };
    const main: RunRef = { id: "course-launch", entryId: ":beacon", role: "editor", processId: "3094", destinationId: desktop.id, build,
        sdkReview: { hostSession: "missing-course-host", hostGeneration: "fixture-generation", sdkRevision: "installed-sdk",
            graphRevision: ref.graphFingerprint, planId: "course-plan", planRevision: "v1", buildFingerprint: build.identity } };
    const server = { ...main, role: "server", processId: "3095" };
    const running: RunSession = { id: main.id, phase: OperationPhase.Running, roles: [main, server], logs: [log],
        outputs: [build], liveLogs: [log.uri], installReceiptId: "course-install", readiness: "ready", nativeState: "running" };
    let destinations: readonly RunDestination[] = [blocked, desktop];
    let buildChoices: readonly BuildAction[] = [action];
    let activeSession = running;
    let sourceChanged = false;
    let reopenCurrent = true;
    let debuggerProgress: "blocked" | "ready" = "blocked";
    const recorded: { method: string; input: unknown }[] = [];
    const updates: TargetRef[] = [];
    const messages: string[] = [];
    const views = new ReadOnlyViews();
    const output = { ...editor.window.createOutputChannel(), info: (message: string) => messages.push(message) } as unknown as vscode.LogOutputChannel;
    const execution = new VsCodeRunDebugViews(context, {
        command: (name, callback) => editor.commands.registerCommand(name, callback),
        async read<T>(method: string, input: unknown): Promise<T> {
            recorded.push({ method, input });
            switch (method) {
                case "sarga/run/destinationOptions":
                    assert.deepEqual(input, { target: ref, build: (input as { build?: ArtefactRef }).build ? build : undefined, entry: ":beacon", role: "editor" });
                    return destinations as T;
                case "sarga/build/destinationActions":
                    assert.deepEqual(input, { target: ref, destinationId: desktop.id });
                    return buildChoices as T;
                case "sarga/actions/context":
                    if ("workflow" in (input as ActionContextSelection).subject) {
                        assert.deepEqual(input, { workspace: ref.workspace, subject: { workflow: { run: main } } });
                        return { scope, actions: [] } as T;
                    }
                    assert.deepEqual(input, selection);
                    return { scope: sourceChanged ? {} : { ...scope, source: { uri: "file:///course/Main.sarga", range: { start: 5, end: 11 } } },
                        actions: [choose("game.run", candidate).action] } as T;
                case "sarga/run/stop":
                case "sarga/debug/detach":
                case "sarga/operations/cancel":
                    return undefined as T;
                case "sarga/artefacts/open":
                    assert.deepEqual(input, build);
                    return { ref: reopenCurrent ? build : { ...build, identity: "superseded-package" },
                        metadata: { availability: "current" } } as T;
                default: throw new Error(`Unexpected SDK request ${method}`);
            }
        },
        async run<T>(method: string, input: unknown, _title: string, observe?: (update: OperationProgress<T>) => void): Promise<T> {
            recorded.push({ method, input });
            if (method === "sarga/debug/launch") {
                const launch = input as { request: BuildRunRequest; role: string };
                assert.equal(launch.role, "editor");
                assert.equal(launch.request.launch.destinationId, desktop.id);
                assert.equal(launch.request.debugGrant?.action, "debug.launch");
                return { run: main } as T;
            }
            assert.ok(observe);
            if (method === "sarga/build/start") {
                const request = input as BuildRequest;
                assert.equal(request.target, ref);
                observe({ operationId: "component-build", sequence: 1, stage: "package", phase: OperationPhase.Running,
                    diagnostics: [], outputs: [build] });
                return { request, primary: build, produced: [build], reused: true } as T;
            }
            if (method === "sarga/run/existing") {
                const request = input as LaunchRequest;
                assert.deepEqual(request.build, build);
                assert.deepEqual(request.roles, ["editor"]);
                assert.equal(request.destinationId, desktop.id);
                assert.equal(request.entry, ":beacon");
                return { ...running, roles: [] } as T;
            }
            if (method === "sarga/run/buildAndRun") {
                const request = input as BuildRunRequest;
                assert.equal(request.build.destinationId, desktop.id);
                assert.equal(request.launch.destinationId, request.build.destinationId);
                assert.equal(request.build.declaredAction, action);
                assert.deepEqual(request.launch.arguments, ["-SaveDir=Beacon Saves"]);
                assert.deepEqual(request.launch.roles, ["editor"]);
                if (request.debugGrant) {
                    assert.equal(request.debugGrant.action, "debug.attach");
                    observe({ operationId: "debug-startup", sequence: 1, stage: "prepare", phase: OperationPhase.Running, diagnostics: [], outputs: [],
                        snapshot: { ...running, readiness: "pending" } as T });
                    observe({ operationId: "debug-startup", sequence: 2, stage: "prepare", phase: OperationPhase.Running, diagnostics: [], outputs: [],
                        snapshot: { ...running, roles: [server] } as T });
                    if (debuggerProgress === "ready") {
                        observe({ operationId: "debug-startup", sequence: 3, stage: "launch", phase: OperationPhase.Running, diagnostics: [], outputs: [],
                            snapshot: { ...running, roles: [main], readiness: "unavailable" } as T });
                    }
                    return { ...running, roles: [], phase: OperationPhase.Completed } as T;
                }
            } else {
                assert.equal(method, "sarga/run/rerun");
                assert.deepEqual((input as { selection: RunRef }).selection, server);
            }
            observe({ operationId: "launch-course", sequence: 1, stage: "build-output", phase: OperationPhase.Reused, diagnostics: [], outputs: [build] });
            observe({ operationId: "launch-course", sequence: 2, stage: "launch", phase: OperationPhase.Running, diagnostics: [],
                outputs: [build], snapshot: running as T });
            if (activeSession.phase === OperationPhase.Completed) {
                observe({ operationId: "launch-course", sequence: 3, stage: "complete", phase: OperationPhase.Completed, diagnostics: [], outputs: [] });
            }
            return activeSession as T;
        },
    }, output, views, target => { updates.push(target); });
    const bindings = execution.bind();
    const handlers = new Map(execution.contextualHandlers());
    const invoke = async (id: string, value?: ContextualActionCandidate) => handlers.get(id)!(choose(id, value));
    const prepare = (value: ContextualActionCandidate, preferences?: { role?: string; destinationId?: string; chooseDestination?: boolean }) =>
        execution.prepareEntry(choose("game.run", value), false, preferences);
    try {
        await assert.rejects(invoke("run.logs"), /Select the exact Sarga execution action/u);
        await assert.rejects(invoke("run.logs", { ...candidate, requiresGradlePreparation: true }), /Prepare Gradle/u);
        await assert.rejects(invoke("run.logs", candidate), /run with logs/u);
        await assert.rejects(invoke("operation.progress", candidate), /current Sarga operation/u);
        await assert.rejects(invoke("game.destination", candidate), /destination reported/u);
        await assert.rejects(invoke("run.restart", { ...candidate, workflow: { run: { ...main, build: { ...build, target: undefined } },
            artefacts: [], logUris: [] } }), /exact Sarga run and role/u);
        await assert.rejects(execution.prepareEntry(choose("game.run"), false), /current Sarga entry/u);
        await assert.rejects(prepare({ ...candidate, diagnostic: problem }), /Verify the installed/u);
        await assert.rejects(prepare(candidate, { role: "former-role" }), /no longer supports the saved Sarga role/u);
        await assert.rejects(prepare({ ...candidate, entryId: ":removed" }), /does not declare the selected Sarga entry/u);
        destinations = [];
        await assert.rejects(prepare(candidate), /no run destinations/u);
        destinations = [blocked, desktop];
        await assert.rejects(prepare(candidate, { destinationId: "retired-sdk-profile" }), /does not offer retired-sdk-profile/u);
        await assert.rejects(prepare(candidate, { destinationId: blocked.id }), /Verify the installed/u);
        const cancel = prepare(candidate, { chooseDestination: true });
        await dismissQuickInput(local, "Sarga run destination");
        assert.equal(await cancel, undefined);
        await invoke("game.destination", { ...candidate, destination: desktop });
        buildChoices = [];
        await assert.rejects(prepare(candidate), /no matching SDK build action/u);
        buildChoices = [action, { ...action, inputRevision: "beacon-2" }];
        const ambiguous = prepare(candidate);
        await dismissQuickInput(local, "Sarga build action");
        assert.equal(await ambiguous, undefined);
        buildChoices = [action];
        const prepared = await prepare(candidate);
        assert.ok(prepared);
        await assert.rejects(execution.launchEntry({ ...prepared, destination: { ...desktop, acceptsArguments: false } }, false, ["-log"]),
            /cannot accept launch arguments/u);
        const staleSource = { ...prepared, invocation: { ...prepared.invocation, scope: { ...scope,
            source: { uri: "file:///course/Main.sarga", range: { start: 5, end: 11 } } } } };
        sourceChanged = true;
        const stale = assert.rejects(execution.launchEntry(staleSource, false, ["-SaveDir=Beacon Saves"]), /authored entry or SDK action changed/u);
        await chooseDialogButton(local, "Build the selected SDK action?", "Approve");
        await chooseDialogButton(local, "Run the selected Sarga target?", "Approve");
        await stale;
        assert.equal(recorded.some(item => item.method === "sarga/run/buildAndRun"), false);
        sourceChanged = false;
        const launch = execution.launchEntry(staleSource, false, ["-SaveDir=Beacon Saves"]);
        await assertDialog(local, "Build the selected SDK action?", desktop.id);
        await chooseDialogButton(local, "Build the selected SDK action?", "Approve");
        await assertDialog(local, "Run the selected Sarga target?", "-SaveDir=Beacon Saves");
        await chooseDialogButton(local, "Run the selected Sarga target?", "Approve");
        await launch;
        assert.deepEqual(execution.activeRuns(ref), [main, server]);
        assert.deepEqual(execution.activeRuns({ ...ref, graphFingerprint: "retired-course" }), []);
        assert.equal(messages.filter(message => message.startsWith("Process started")).length, 2);
        assert.equal(messages.filter(message => message.startsWith("Install receipt · course-install")).length, 1);
        assert.ok(messages.includes("Build reused"));
        assert.ok(messages.includes("Runtime readiness · ready"));

        const runningChoice = (run: RunRef) => ({ ...candidate, workflow: { run, artefacts: [log], logUris: [log.uri] } });
        await invoke("run.logs", runningChoice(main));
        const rendered = editor.window.activeTextEditor?.document.getText() ?? "";
        assert.match(rendered, /editor · process 3094/u);
        assert.equal(rendered.split(log.uri).length - 1, 1);
        await invoke("run.detach", runningChoice(main));
        assert.deepEqual(recorded.at(-1), { method: "sarga/debug/detach", input: main });
        const operationChoice = { ...candidate, workflow: { active: { id: "launch-course", workspace: ref.workspace }, artefacts: [log], logUris: [] } };
        await invoke("operation.progress", operationChoice);
        assert.match(editor.window.activeTextEditor?.document.getText() ?? "", /"id": "launch-course"/u);
        await invoke("operation.logs", operationChoice);
        assert.match(editor.window.activeTextEditor?.document.getText() ?? "", /launch-course/u);
        editor.workspace.isTrusted = false;
        const prev = recorded.length;
        await invoke("operation.cancel", operationChoice);
        await invoke("run.detach", runningChoice(main));
        await invoke("run.stop", runningChoice(main));
        assert.equal(recorded.length, prev);
        editor.workspace.isTrusted = true;
        await invoke("operation.cancel", candidate);
        assert.equal(recorded.length, prev);
        await invoke("operation.cancel", operationChoice);
        assert.deepEqual(recorded.at(-1), { method: "sarga/operations/cancel", input: { id: "launch-course" } });
        await invoke("run.stop", runningChoice(main));
        assert.deepEqual(recorded.at(-1), { method: "sarga/run/stop", input: main });
        assert.deepEqual(execution.activeRuns(ref), [server]);
        activeSession = { ...running, phase: OperationPhase.Completed, roles: [] };
        const restart = invoke("run.restart", runningChoice(server));
        await assertDialog(local, "Rerun the recorded Sarga build?", "server · process 3095");
        await chooseDialogButton(local, "Rerun the recorded Sarga build?", "Approve");
        await restart;
        assert.deepEqual(execution.activeRuns(ref), []);
        assert.ok(updates.every(target => target === ref));
        assert.equal(messages.filter(message => message.startsWith("Install receipt · course-install")).length, 1);

        await assert.rejects(execution.buildContext({ ...candidate, target: undefined }), /owns this build action/u);
        await assert.rejects(execution.buildContext({ ...candidate, diagnostic: problem }), /Verify the installed/u);
        await assert.rejects(execution.buildContext({ ...candidate, requiresGradlePreparation: true }), /Resolve dependencies/u);
        const simple = execution.buildContext({ ...candidate, buildAction: undefined });
        await fillInputBox(local, "Sarga build action", "compile");
        await acceptPrompt();
        await chooseDialogButton(local, "Build the selected target?", "Approve");
        await simple;
        const compiled = recorded.at(-1)?.input as BuildRequest;
        assert.deepEqual([compiled.action, compiled.platform, compiled.architecture], ["compile", "jvm", "any"]);
        const cancelledRole = execution.buildContext({ ...candidate, role: undefined });
        await dismissQuickInput(local, "Sarga build role");
        await cancelledRole;
        const packaged = execution.buildContext({ ...candidate, role: undefined, destination: desktop });
        await chooseQuickPickItem(local, "Sarga build role", "editor");
        await chooseDialogButton(local, "Build the selected SDK action?", "Approve");
        await packaged;
        const packagedInput = recorded.at(-1)?.input as BuildRequest;
        assert.equal(packagedInput.destinationId, desktop.id);
        assert.equal(packagedInput.role, "editor");
        assert.ok(messages.some(message => message.startsWith("Build reused · editor")));

        const saved = { ...candidate, evidence: { ref: build } };
        await assert.rejects(invoke("run.saved-build", { ...saved, target: undefined }), /owns this Sarga build/u);
        reopenCurrent = false;
        await assert.rejects(invoke("run.saved-build", saved), /does not match the reviewed Sarga build/u);
        reopenCurrent = true;
        await invoke("run.saved-build", saved);
        await assertWebview(local, "Sarga Run", `(() => {
            const button = document.querySelector('[data-action="run"]');
            if (!button || button.disabled) return false;
            button.click();
            return true;
        })()`);
        await assertDialog(local, "Run the selected Sarga target?", build.identity);
        await chooseDialogButton(local, "Run the selected Sarga target?", "Approve");
        await until(() => recorded.at(-1)?.method === "sarga/run/existing" || undefined, "Saved build launch");
        const start = (mode?: "debug.launch" | "debug.attach") => execution.launchEntry(prepared, true, ["-SaveDir=Beacon Saves"], mode);
        const dismissed = start();
        await chooseDialogButton(local, "Build the selected SDK action?", "Approve");
        await chooseDialogButton(local, "Run the selected Sarga target?", "Approve");
        await dismissQuickInput(local, "Sarga debugger startup");
        await dismissed;
        const nativeSelection = new Map<string, unknown>();
        const tracker = editor.debug.registerDebugAdapterTrackerFactory("sarga", {
            createDebugAdapterTracker: () => ({ onWillReceiveMessage(message) {
                if (message.command === "launch" || message.command === "attach") nativeSelection.set(message.command, message.arguments);
            } }),
        });
        try {
            const stopped = assert.rejects(start("debug.launch"), /debug session could not start/u);
            await chooseDialogButton(local, "Build the selected SDK action?", "Approve");
            await chooseDialogButton(local, "Run the selected Sarga target?", "Approve");
            await chooseDialogButton(local, "Stop before game starts", "Approve");
            await chooseDialogButton(local, "Internal error.", "Cancel");
            await stopped;
            assert.deepEqual(recorded.at(-1), { method: "sarga/run/stop", input: main });
            const adopted = nativeSelection.get("launch") as { sarga?: { snapshot?: { run: RunRef } } };
            assert.deepEqual(adopted.sarga?.snapshot?.run, main);
            assert.deepEqual(execution.activeRuns(ref), []);

            for (const ready of ["blocked", "ready"] as const) {
                debuggerProgress = ready;
                const handoff = assert.rejects(start("debug.attach"), ready === "ready"
                    ? /debug session could not start/u : /did not start the reviewed debugger role/u);
                await chooseDialogButton(local, "Build the selected SDK action?", "Approve");
                await chooseDialogButton(local, "Run the selected Sarga target?", "Approve");
                await chooseDialogButton(local, "Attach after startup", "Approve");
                if (ready === "ready") await chooseDialogButton(local, "Internal error.", "Cancel");
                await handoff;
            }
            const attachment = nativeSelection.get("attach") as { sarga?: { run: RunRef; expectedBuild: string } };
            assert.deepEqual(attachment.sarga?.run, main);
            assert.equal(attachment.sarga?.expectedBuild, build.identity);
            assert.deepEqual(recorded.at(-1), { method: "sarga/run/stop", input: main });
            assert.deepEqual(execution.activeRuns(ref), []);
        } finally { tracker.dispose(); }
    } finally {
        bindings.forEach(item => item.dispose());
        views.dispose();
    }
});

test("selects Animation and Game projects in the sidebar and rejects actions from the old selection", async () => {
    const animation = { ...target("band"), workspace: { root: URI.file(join(directory, "LotusRing")).toString(), id: "lotus", revision: 1 } };
    const game = { ...target("beacon-game"), workspace: { root: URI.file(join(directory, "Beacon Run")).toString(), id: "beacon", revision: 1 } };
    const gameModel = info(game, {
        gameTarget: { engine: "unreal", engineBaseline: "5.8.4", target: {
            targetId: ":beacon-game", role: "client", platform: "macos", abi: "arm64",
            toolProfileId: "unreal-editor", toolProfileRevision: "beacon-profile",
        } },
        buildActions: [{
            id: "beacon-package", variant: "development", roles: ["client"], platform: "macos", architecture: "arm64",
            profile: "desktop", toolchain: "unreal-editor", inputRevision: "beacon-input", stages: ["package"], prerequisites: [],
            selectionFingerprint: "beacon-build", native: {
                engine: "unreal", engineBaseline: "5.8.4", role: "client", toolchainRevision: "beacon-profile",
                entryIds: [":course-play"], inputIds: [],
            },
        }],
    });
    let discoveries = 0;
    const updates = new Emitter<ProjectChange>();
    const tree = new VsCodeProjectTree({ onProjectChanged: updates.event }, new ProjectTreeInventory({
        async read<T>(method: string, input: unknown): Promise<T> {
            assert.equal(method, "sarga/build/actions");
            assert.deepEqual(input, game);
            discoveries++;
            return gameModel.buildActions as T;
        },
    }), {
        storyboards: async () => [], openBoard: async () => {},
        openModule: async () => assert.fail("This fixture has no Presentation modules."),
    });
    const subjects: InstanceType<typeof ProjectTreeItem>[] = [];
    tree.bind(context.extensionUri, undefined, async item => { subjects.push(item); });
    const sidebar = editor.openSidebar("sarga.projects");
    assert.ok(sidebar);
    try {
        sidebar.evaluate("true");
        updates.fire({ root: animation.workspace.root, project: project(animation), diagnostics: [], needsImport: false });
        updates.fire({ root: game.workspace.root, project: project(game, [{ ...gameModel, buildActions: [],
            capabilities: { ...gameModel.capabilities, available: ["build.actions.list"] } }]), diagnostics: [], needsImport: false });
        const selected = (label: string) => until(() => sidebar.evaluate(
            `document.querySelector("#projects").selectedOptions[0]?.textContent === ${JSON.stringify(label)}`) ? true : undefined, label);
        const choose = (label: string) => sidebar.evaluate(`(() => {
            const select = document.querySelector("#projects");
            select.value = Array.from(select.options).find(option => option.textContent === ${JSON.stringify(label)}).value;
            select.dispatchEvent(new Event("change"));
        })()`);
        const row = (label: string) =>
            `Array.from(document.querySelectorAll(".summary")).find(row => row.textContent === ${JSON.stringify(label)})`;
        const visible = (label: string) => until(() => sidebar.evaluate(`!!(${row(label)})`) ? true : undefined, label);
        const contextFor = (label: string) => sidebar.evaluate(`JSON.parse((${row(label)}).parentElement.dataset.vscodeContext)`);

        await selected("LotusRing");
        assert.equal(sidebar.evaluate(`!!(${row("Root module")})`), false);
        assert.equal(sidebar.evaluate(`!!(${row("Game Targets")})`), false);
        assert.equal(sidebar.evaluate(`!!(${row("band")})`), false);
        assert.equal(editor.registeredCommand("sarga.projectViewActions"), false);
        assert.equal(editor.registeredCommand("sarga.operationActions"), false);
        assert.equal(editor.registeredCommand("sarga.resourceActions"), false);
        assert.equal(editor.registeredCommand("sarga.actions"), false);

        choose("Beacon Run");
        await selected("Beacon Run");
        await visible("Game Targets");
        await visible("beacon-game");
        const oldAction = contextFor("beacon-game");
        await editor.commands.executeCommand("sarga.projectItem.open", oldAction);
        assert.deepEqual(subjects.at(-1)?.selection.target, game);
        assert.equal(discoveries, 0);
        sidebar.evaluate(`(${row("beacon-game")}).parentElement.querySelector(".disclosure").click()`);
        await visible("course-play");
        assert.equal(discoveries, 1);
        await editor.commands.executeCommand("sarga.collapseProjectTree");
        assert.equal(sidebar.evaluate(`(${row("Game Targets")}).parentElement.getAttribute("aria-expanded")`), "false");

        choose("LotusRing");
        await selected("LotusRing");
        await editor.commands.executeCommand("sarga.projectItem.open", oldAction);
        assert.equal(subjects.length, 1);
        assert.equal((await tree.getChildren())[0].selection.root, animation.workspace.root);

        updates.fire({ root: game.workspace.root, project: project(game), diagnostics: [], needsImport: false });
        choose("Beacon Run");
        await selected("Beacon Run");
        assert.equal(sidebar.evaluate(`!!(${row("Game Targets")})`), false);
        assert.equal(sidebar.evaluate(`!!(${row("beacon-game")})`), false);
    } finally {
        sidebar.dispose();
        tree.dispose();
        updates.dispose();
    }
});

test("reloads only the expanded branch and discards an older inventory reply", async () => {
    const ref = target("lotus-ring");
    const projectChanges = new Emitter<ProjectChange>();
    const inventoryChanges = new Emitter<WorkspaceInventoryChange>();
    let reads = 0;
    let cancelled = false;
    let finishOld!: () => void;
    const tree = new VsCodeProjectTree({
        onProjectChanged: projectChanges.event,
        onInventoryChanged: inventoryChanges.event,
    }, new ProjectTreeInventory({
        async read<T>(method: string, value: unknown, signal?: vscode.CancellationToken): Promise<T> {
            assert.equal(method, "sarga/project/buildHierarchy");
            assert.deepEqual(value, ref.workspace);
            const first = ++reads === 1;
            if (first) {
                signal?.onCancellationRequested(() => { cancelled = true; });
                await new Promise<void>(resolve => { finishOld = resolve; });
            }
            return { revision: first ? "previous" : "current", diagnostics: [], placements: [], items: [{
                id: "lotus-ring-production", kind: 0,
                selector: first ? ":old-production" : ":lotus-ring-production", outputs: [], uses: [], usedBy: [], measurementInputs: [],
            }] } as T;
        },
    }), {
        storyboards: async () => [], openBoard: async () => {},
        openModule: async () => assert.fail("This fixture has no Presentation modules."),
    });
    tree.bind(context.extensionUri);
    const sidebar = editor.openSidebar("sarga.projects");
    assert.ok(sidebar);
    const row = (label: string) =>
        `Array.from(document.querySelectorAll(".summary")).find(row => row.textContent === ${JSON.stringify(label)})`;
    const visible = (label: string) => until(() => sidebar.evaluate(`!!(${row(label)})`) ? true : undefined, label);
    const toggle = (label: string) => sidebar.evaluate(`(${row(label)}).parentElement.querySelector(".disclosure").click()`);
    const changed = (sequence: number, sections: WorkspaceInventoryChange["sections"]) =>
        inventoryChanges.fire({ workspace: ref.workspace, sections, sequence });
    try {
        sidebar.evaluate("true");
        projectChanges.fire({ root: ref.workspace.root, project: project(ref), diagnostics: [], needsImport: false });
        await visible("Pipelines");
        changed(1, ["PIPELINES"]);
        assert.equal(reads, 0);
        toggle("Pipelines");
        await until(() => reads === 1 ? true : undefined, "first pipeline read");
        changed(2, ["TESTS"]);
        assert.equal(reads, 1);
        changed(3, ["PIPELINES"]);
        await visible("lotus-ring-production");
        assert.equal(cancelled, true);
        assert.equal(reads, 2);
        finishOld();
        await new Promise<void>(resolve => setImmediate(resolve));
        assert.equal(sidebar.evaluate(`!!(${row("old-production")})`), false);
        assert.equal(sidebar.evaluate(`!!(${row("lotus-ring-production")})`), true);

        toggle("Pipelines");
        changed(4, ["PIPELINES"]);
        assert.equal(reads, 2);
        toggle("Pipelines");
        await visible("lotus-ring-production");
        assert.equal(reads, 3);
    } finally {
        finishOld?.();
        sidebar.dispose();
        tree.dispose();
        inventoryChanges.dispose();
        projectChanges.dispose();
    }
});

test("reports the selected module, missing declaration and unreadable dependency without starting a build", async () => {
    const rootUri = URI.file(directory);
    const module = Utils.joinPath(rootUri, "lighting");
    const empty = Utils.joinPath(rootUri, "empty");
    const source = Utils.joinPath(module, "Rig.sarga");
    await mkdir(module.fsPath);
    await mkdir(empty.fsPath);
    await writeFile(source.fsPath, "class LightingRig {}\n");
    const rootTarget = { ...target("base"), dialect: "JAVA" as const };
    const lighting = { ...rootTarget, target: "lighting", module: ":lighting" };
    const problem = { code: "MISSING_LIGHTING_PROFILE", message: "Verify the lighting profile", severity: "warning" as const };
    const dependency: ArtefactRef = { target: lighting, uri: Utils.joinPath(module, "lighting.jar").toString(),
        identity: "lighting-pin", format: "jar" };
    const moduleTarget = info(lighting, {
        sources: [module.toString()], profileIds: ["jdk21"],
        dependencies: [{ coordinate: "lighting:core:1.0", kind: "sargaLibrary" }, { coordinate: "lighting:tools:1.0", kind: "jvmModule", binary: dependency }],
        capabilities: { revision: "lighting-revision", available: ["build"], unavailable: { "debug": problem } },
        buildActionDiagnostics: [problem],
    });
    const snapshot = { ...project(rootTarget, [info(rootTarget), moduleTarget]), declaredModules: {
        ":lighting": module.toString(), ":empty": empty.toString(),
    }, problems: [problem] };
    let owner: ProjectChange | undefined = { root: rootTarget.workspace.root, project: snapshot, diagnostics: [problem], needsImport: false };
    const opened: { title: string; text: string }[] = [];
    const requests: string[] = [];
    const details = new VsCodeTargetDetails({ projectFor: async () => owner }, {
        command: (name, callback) => editor.commands.registerCommand(name, callback),
        async read<T>(method: string, input: unknown): Promise<T> {
            requests.push(method);
            if (method === "sarga/project/current") {
                assert.deepEqual(input, snapshot.workspace);
                return snapshot as T;
            }
            assert.equal(method, "sarga/artefacts/open");
            assert.deepEqual(input, dependency);
            return { ref: dependency, diagnostics: [problem] } as T;
        },
    }, { open: async (title, text) => { opened.push({ title, text }); } });
    const binding = details.bind();
    try {
        const doc = await editor.workspace.openTextDocument(source);
        await editor.window.showTextDocument(doc);
        const inspect = editor.commands.executeCommand("sarga.inspectTarget");
        await chooseQuickPickItem(local, "Inspect compiled dependency (optional)", "lighting:tools:1.0");
        await inspect;
        const [targetView, archiveView] = opened;
        assert.equal(targetView.title, "Sarga targets · :lighting");
        assert.match(targetView.text, /Java syntax/u);
        assert.match(targetView.text, /Sarga library: lighting:core:1\.0/u);
        assert.match(targetView.text, /Tool profiles: jdk21/u);
        assert.doesNotMatch(targetView.text, /: · base|Project declaration/u);
        assert.equal(targetView.text.split("Verify the lighting profile").length - 1, 2);
        assert.match(archiveView.text, /did not return a readable archive view/u);
        assert.match(archiveView.text, /MISSING_LIGHTING_PROFILE/u);

        const emptyNode = new ProjectTreeItem("module", "empty", "Empty", { root: rootTarget.workspace.root, module: ":empty" });
        await details.open(emptyNode);
        assert.match(opened.at(-1)!.text, /No targets are declared/u);
        const oldModule = new ProjectTreeItem("module", "archived", "Archived", { root: rootTarget.workspace.root, module: ":archived" });
        await assert.rejects(details.open(oldModule), /module is no longer available/u);
        await assert.rejects(details.open(root, { ...lighting, target: "archived" }), /target is no longer available/u);
        assert.deepEqual(requests, ["sarga/project/current", "sarga/artefacts/open",
            "sarga/project/current", "sarga/project/current", "sarga/project/current"]);
        owner = { ...owner!, project: undefined, needsImport: true };
        await details.open(root);
        assert.match(opened.at(-1)!.text, /MISSING_LIGHTING_PROFILE/u);
        owner = undefined;
        await assert.rejects(details.open(root), /discovered Sarga project/u);
        editor.setFolders([]);
        await editor.commands.executeCommand("workbench.action.closeActiveEditor");
        await details.open(undefined);
        assert.equal(requests.length, 5);
    } finally { binding.dispose(); }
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
