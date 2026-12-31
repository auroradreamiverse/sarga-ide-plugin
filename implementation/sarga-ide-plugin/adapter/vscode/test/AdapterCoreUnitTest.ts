import { strict as assert } from "node:assert";
import { test } from "node:test";
import { Script } from "node:vm";
import { CancellationToken } from "vscode-jsonrpc/node";
import type { ActionContextResult, ActionContextSelection, ContextualActionCandidate } from "../src/ActionContextProtocol";
import { isCurrentActionSource } from "../src/ActionSourceSelection";
import { linkedUnrealAssetPipeline, nativeAssetStages } from "../src/AssetPipeline";
import type { AssetRecipe, AssetView, PipelineEntry, PipelineGraph, PipelineSlot, StoryboardView } from "../src/CreativeProtocol";
import { presentationResource } from "../src/CreativeProtocol";
import { ProjectTreeInventory } from "../src/ProjectTreeInventory";
import { pipelineDocument } from "../src/PipelineViewDocument";
import { OperationPhase } from "../src/SargaProtocol";
import type { ArtefactSummary, BuildAction, Page, RunDestination, RunRef, TargetRef, TestCaseRef, TestCaseResult } from "../src/SargaProtocol";
import { readSavedArtefacts } from "../src/SavedArtefacts";
import { testOutcome } from "../src/TestOutcome";
import { parseRunArguments, pinRunSource, restoreRunRange, runEntries, sameRunEntry, sourceDigest } from "../src/RunEntrySelections";
import { matchesLaunchBuild, matchesSavedLaunch, runDestinationKey, selectRole } from "../src/ContextualLaunchSelection";

const target: TargetRef = {
    workspace: { id: "course", root: "file:///workspace/Course", revision: 3 },
    module: ":", target: "course", sdk: "sarga", graphFingerprint: "beacon-graph-3", dialect: "KOTLIN",
};
const beacon: AssetView = {
    asset: {
        target, receiptId: "beacon-content", uri: "file:///workspace/Course/Beacon.unreal-content",
        identity: "/Game/Props/Beacon/StaticMeshes/Beacon", format: "sarga.unreal.content",
    },
    metadata: {
        availability: "current", workflowGraphRevision: "beacon-graph-3", workflowOutputId: "content",
        stageId: "import-beacon", nativeAsset: "true", formatVersion: "1", pipelineRef: ":beacon-content",
    },
    dependencies: [], usedBy: [], variants: [], previews: [], settings: {}, diagnostics: [],
};
const directReimport: AssetRecipe = {
    id: "reimport-beacon", revision: "beacon-graph-3", action: "reimport", profile: "unreal-editor",
    destination: "desktop-editor-play", inputs: [], outputs: [], settings: {}, prerequisites: [],
    native: {
        source: { receiptId: "beacon-mesh", digest: "source-digest" },
        project: { receiptId: "course-project", digest: "project-digest" },
        prior: { receiptId: "beacon-content", digest: "prior-digest" },
        packagePath: beacon.asset.identity, settingsSchema: "sarga.unreal.asset-import",
    },
};

test("renders the Pipelines stage legend with keyboard focus and the active theme's colors", () => {
    const markup = pipelineDocument("run-panel-test");
    for (const role of ["waiting", "running", "succeeded", "reused", "failed", "blocked", "cancelled"]) {
        assert.ok(markup.includes(`.${role}{color:`));
        assert.ok(markup.includes(`${role}:[`));
    }
    assert.ok(markup.includes("forced-colors:active"));
    assert.ok(markup.includes("--vscode-focusBorder"));
    assert.ok(markup.includes('aria-label="Stage status legend"'));
    const inline = markup.match(/<script nonce="run-panel-test">([\s\S]+)<\/script>/u)?.[1];
    assert.ok(inline);
    assert.doesNotThrow(() => new Script(inline));
});

test("admits only literal loopback Presentation view grants with an allocated port", () => {
    const arrival = presentationResource("http://127.0.0.1:49162/presentation/playback/arrival-lease");
    assert.equal(arrival.origin, "http://127.0.0.1:49162");
    assert.equal(arrival.pathname, "/presentation/playback/arrival-lease");
    assert.equal(presentationResource("http://[::1]:49163/media/arrival-frame").origin, "http://[::1]:49163");
    for (const uri of [
        "http://127.0.0.1/presentation/playback/arrival-lease",
        "http://localhost:49162/presentation/playback/arrival-lease",
        "http://127.0.0.1.example.org:49162/presentation/playback/arrival-lease",
        "http://2130706433:49162/presentation/playback/arrival-lease",
        "http://user@127.0.0.1:49162/presentation/playback/arrival-lease",
        "http://127.0.0.1:49162/presentation/playback/arrival-lease#unexpected",
        "file:///workspace/build/presentation/animatics/arrival.mp4",
    ]) {
        assert.throws(() => presentationResource(uri));
    }
});

test("uses a pipeline fallback only for a current native receipt without a direct import recipe", () => {
    assert.equal(linkedUnrealAssetPipeline(beacon), ":beacon-content");
    const authoredAsset = {
        ...beacon, metadata: { ...beacon.metadata, workflowOutputId: "asset", nativeAsset: "" },
    };
    assert.equal(linkedUnrealAssetPipeline(authoredAsset), ":beacon-content");
    const invalidMetadata: readonly Readonly<Record<string, string>>[] = [
        { workflowOutputId: "texture" }, { nativeAsset: "" }, { availability: "stale" }, { workflowGraphRevision: "" },
    ];
    for (const metadata of invalidMetadata) {
        assert.equal(linkedUnrealAssetPipeline({ ...beacon, metadata: { ...beacon.metadata, ...metadata } }), undefined);
    }
    assert.equal(linkedUnrealAssetPipeline({ ...beacon, recipes: [directReimport] }), undefined);
    assert.equal(linkedUnrealAssetPipeline({ ...beacon, asset: { ...beacon.asset, receiptId: undefined } }), undefined);
});

test("keeps the paged pipeline registration and its owning target on the inventory item", async () => {
    const ref = { ...beacon.asset, identity: "course-artefacts", format: "sarga.pipeline.yaml",
        uri: "file:///workspace/Course/pipelines/course-artefacts.yaml", receiptId: undefined };
    const registered: PipelineEntry = { id: ":course-artefacts", name: "Course Artefacts", runnable: true, revision: "pipeline-4", ref };
    const unavailable: PipelineEntry = { id: ":missing-import", name: "Missing Import", runnable: false, revision: "pipeline-4" };
    const { inventory, reads } = inventoryFixture({ revision: "catalogue-4", next: "page-3", items: [registered, unavailable] });
    const page = await inventory.read("pipelines", target, "page-2", CancellationToken.None);
    assert.deepEqual(reads, [["sarga/pipelines/list", { target, cursor: "page-2" }, CancellationToken.None]]);
    assert.deepEqual(page, { revision: "catalogue-4", next: "page-3", items: [
        { id: registered.id, label: registered.name, detail: registered.id, resource: ref.uri, actionSubject: {
            workflow: { pipeline: { request: { target, pipeline: ref, registration: registered, inputs: [] } } },
        } },
        { id: unavailable.id, label: unavailable.name, detail: unavailable.id, resource: undefined, actionSubject: undefined },
    ] });
});

test("keeps an authored storyboard distinct from a saved receipt at the same URI", async () => {
    const authored: StoryboardView = {
        board: { ...beacon.asset, uri: "file:///workspace/Course/storyboards/Arrival.sarga",
            identity: ":arrival", format: "sarga.storyboard", receiptId: undefined },
        title: "Arrival", revision: "board-4", shots: [], diagnostics: [], outputs: [], groups: [],
    };
    const retained = { ...authored, revision: "board-3", board: { ...authored.board, receiptId: "arrival-receipt-3" } };
    const { inventory, reads } = inventoryFixture({ revision: "catalogue-4", items: [authored, retained] });
    const page = await inventory.read("storyboards", target, undefined, CancellationToken.None);
    assert.deepEqual(reads, [["sarga/storyboards/list", { target, cursor: undefined }, CancellationToken.None]]);
    assert.deepEqual(page.items.map(item => [item.id, item.label, item.actionSubject]), [
        [JSON.stringify([authored.board.uri, authored.board.identity]), "Arrival", { evidence: { storyboard: { board: authored.board } } }],
        ["arrival-receipt-3", "Arrival", { evidence: { storyboard: { board: retained.board } } }],
    ]);
});

test("keeps asset names and availability paired with their exact receipts", async () => {
    const hero = { ...beacon, metadata: { name: "Beacon Prop", availability: "current" } };
    const prior = {
        ...beacon, asset: { ...beacon.asset, uri: "file:///workspace/Course/Beacon%20Proxy.unreal-content", receiptId: "proxy-2" },
        metadata: { availability: "stale" },
    };
    const { inventory, reads } = inventoryFixture({ revision: "assets-4", items: [hero, prior] });
    const { items } = await inventory.read("assets", target, "before-proxy", CancellationToken.None);
    assert.deepEqual(reads, [["sarga/assets/search", { target, cursor: "before-proxy", locations: [] }, CancellationToken.None]]);
    assert.deepEqual(items.map(item => [item.label, item.detail, item.actionSubject]), [
        ["Beacon Prop", "current", { evidence: { asset: hero.asset } }],
        ["Beacon Proxy.unreal-content", "stale", { evidence: { asset: prior.asset } }],
    ]);
});

test("retains result format and receipt when availability is absent", async () => {
    const result = { ...beacon.asset, uri: "file:///workspace/Course/results/Final%20Frame.png",
        format: "image/png", receiptId: "frame-64" };
    const manifest = { ...beacon.asset, uri: "sarga:workspace", format: "sarga.manifest", receiptId: "manifest-2" };
    const { inventory, reads } = inventoryFixture({ revision: "results-5", items: [
        { ref: result, metadata: { availability: "current" } }, { ref: manifest, metadata: {} },
    ] });
    const { items } = await inventory.read("results", target, undefined, CancellationToken.None);
    assert.deepEqual(reads, [["sarga/artefacts/list", { target, cursor: undefined }, CancellationToken.None]]);
    assert.deepEqual(items.map(item => [item.label, item.detail, item.actionSubject]), [
        ["Final Frame.png", "image/png · current", { evidence: { result } }],
        ["workspace", "sarga.manifest", { evidence: { result: manifest } }],
    ]);
});

test("groups SDK tests by suite without losing cases with the same local ID", async () => {
    const main: TestCaseRef = { id: "BeaconReady", suite: "Smoke", target, roles: ["editor"] };
    const extra = { ...main, id: "DoorReady", native: {
        modes: [], destinationIds: [], cellChoices: [], destinations: [],
        source: "file:///workspace/Course/src/test/sarga/Doors.sarga",
    } };
    const other = { ...main, suite: "Nightly" };
    const { inventory, reads } = inventoryFixture([main, extra, other]);
    const { items, revision } = await inventory.read("tests", target, undefined, CancellationToken.None);
    assert.deepEqual(reads, [["sarga/tests/discover", target, CancellationToken.None]]);
    assert.equal(revision, target.graphFingerprint);
    assert.deepEqual(items.map(item => [JSON.parse(item.id), item.actionSubject]), [
        [["suite", "Smoke"], { workflow: { test: { test: main, suite: true } } }],
        [["suite", "Nightly"], { workflow: { test: { test: other, suite: true } } }],
        [["Smoke", "BeaconReady"], { workflow: { test: { test: main } } }],
        [["Smoke", "DoorReady"], { workflow: { test: { test: extra } } }],
        [["Nightly", "BeaconReady"], { workflow: { test: { test: other } } }],
    ]);
    assert.equal(items[3].resource, extra.native.source);
});

test("targets each active native run role by its exact process", async () => {
    const editor: RunRef = { id: "course-9", build: beacon.asset, entryId: ":course-play", destinationId: "desktop-packaged",
        role: "editor", processId: "51432" };
    const server = { ...editor, role: "server", entryId: undefined, processId: "51433" };
    const { inventory, reads } = inventoryFixture(undefined, selected => {
        assert.deepEqual(selected, target);
        return [editor, server];
    });
    const { items, revision } = await inventory.read("runs", target, undefined, CancellationToken.None);
    assert.deepEqual(reads, []);
    assert.equal(revision, target.graphFingerprint);
    assert.deepEqual(items.map(item => [JSON.parse(item.id), item.label, item.detail, item.actionSubject]), [
        [["course-9", "editor"], ":course-play", "editor · desktop-packaged · process 51432", { workflow: { run: editor } }],
        [["course-9", "server"], "server", "server · desktop-packaged · process 51433", { workflow: { run: server } }],
    ]);
});

function inventoryFixture(reply: unknown, activeRuns: (selection: TargetRef) => readonly RunRef[] = () => []) {
    const reads: unknown[][] = [];
    // Supply inventory data at the request boundary so projection tests need no native build.
    const inventory = new ProjectTreeInventory({
        async read<T>(...request: unknown[]): Promise<T> {
            reads.push(request);
            return reply as T;
        },
    }, activeRuns, resource => decodeURIComponent(new URL(resource).pathname));
    return { inventory, reads };
}

test("offers only native import stages that consume the exact retained output", () => {
    const producer = { kind: "stage", identity: beacon.metadata.stageId, outputId: "content" };
    const prior: PipelineSlot = { id: "prior", type: beacon.asset.format, version: 1, shape: "one", producer };
    const importStage = stage("import-alternate", "Import Beacon", "sarga.unreal.asset-import", { ...prior, id: "asset" });
    const reimportStage = stage("reimport-beacon", "Update Beacon", "sarga.unreal.asset-reimport", prior);
    const decoys: PipelineSlot[] = [
        { ...prior, id: "project" },
        { ...prior, producer: undefined },
        { ...prior, producer: { ...producer, kind: "external" } },
        { ...prior, producer: { ...producer, identity: "import-column" } },
        { ...prior, producer: { ...producer, outputId: "metadata" } },
        { ...prior, type: "sarga.unreal.project" },
        { ...prior, version: 2 },
    ];
    const graph: PipelineGraph = {
        revision: "beacon-graph-3", inputRevision: "beacon-input-3", resolved: true, handoffs: [],
        dependencies: {}, diagnostics: [],
        nodes: [
            { id: "setup", label: "Setup", inputTypes: {}, outputTypes: {} },
            importStage,
            stage("package", "Package Course", "sarga.unreal.package", prior),
            ...decoys.map((input, index) => stage(`other-${index}`, "Different asset", "sarga.unreal.asset-reimport", input)),
            reimportStage,
        ],
    };
    assert.deepEqual(nativeAssetStages(beacon, graph), [
        { label: "Import · Import Beacon", stageId: "import-alternate", anchorSlot: "asset" },
        { label: "Reimport · Update Beacon", stageId: "reimport-beacon", anchorSlot: "prior" },
    ]);
    assert.deepEqual(nativeAssetStages(beacon, { ...graph, revision: "beacon-graph-4" }), []);
    assert.deepEqual(nativeAssetStages(beacon, { ...graph, inputRevision: undefined }), []);
});

function stage(id: string, label: string, operation: string, input: PipelineSlot): PipelineGraph["nodes"][number] {
    return {
        id, label, inputTypes: { [input.id]: input.type }, outputTypes: {},
        sdkStage: { operation, operationVersion: 1, executor: "unreal-editor", inputs: [input], outputs: [] },
    };
}

test("reads successive pages for the exact target and format in SDK receipt order", async () => {
    const current = { ref: beacon.asset, metadata: beacon.metadata };
    const older = { ...current, ref: { ...current.ref, receiptId: "prior-beacon-content" } };
    const reader = receiptPages([
        { revision: "receipt-list-4", items: [current], next: "next-page" },
        { revision: "receipt-list-4", items: [older] },
    ]);
    assert.deepEqual(await readSavedArtefacts(reader, target, beacon.asset.format), [current, older]);
    assert.deepEqual(reader.selections, [undefined, "next-page"].map(cursor => ({ target, format: beacon.asset.format, cursor })));
});

test("rejects a changed inventory or a repeated cursor reported by the SDK", async () => {
    const first = { revision: "receipt-list-4", items: [], next: "next-page" };
    await assert.rejects(readSavedArtefacts(receiptPages([first, { ...first, revision: "receipt-list-5" }]), target),
        /receipt inventory changed/u);
    const repeated = receiptPages([first, first]);
    await assert.rejects(readSavedArtefacts(repeated, target), /same artefact page twice/u);
    assert.equal(repeated.selections.length, 2);
});

function receiptPages(responses: readonly Page<ArtefactSummary>[]) {
    const selections: unknown[] = [];
    return {
        selections,
        // A live SDK cannot deliberately repeat a cursor or change a pinned inventory to test the adapter's rejection.
        async read<T>(method: string, selection: unknown): Promise<T> {
            assert.equal(method, "sarga/artefacts/list");
            const page = responses[selections.length];
            assert.ok(page, "Expected one read per returned cursor.");
            selections.push(selection);
            return page as T;
        },
    };
}

const distance: TestCaseResult = {
    test: { id: "incorrect-distance", suite: "units", target: { ...target, target: "smoke" }, roles: ["main"] },
    destination: {
        id: "local-desktop", kind: "local-desktop", platform: "linux", version: "21", architecture: "x64",
        capabilities: { available: [], unavailable: {}, revision: "local-jvm-21" },
        launchFormats: ["jvm-class-archive"], readiness: [], acceptsArguments: true, prerequisites: [],
    },
    status: "failed", duration: "PT0.03S", evidence: [], diagnostics: [],
};

test("reports the exact failed test cell, evidence, assertion and retry origin", () => {
    const receipt = {
        uri: "file:///workspace/Distance/results/matrix.json", identity: "distance-matrix", format: "sarga-test-matrix",
    };
    const diagnostic = { code: "ASSERTION_FAILED", severity: "error", message: "Expected 2.5m, observed 25m." };
    const cell = {
        ...distance,
        evidence: [receipt],
        diagnostics: [diagnostic],
        native: {
            matrixId: "distance-matrix", cellId: "distance-main-retry", roleId: "main", mode: "sarga-assertions",
            retryOf: "distance-main",
            assertions: [
                { id: "distance-is-finite", passed: true },
                { id: "distance-is-correct", passed: false, message: diagnostic.message },
            ],
            logs: ["file:///workspace/Distance/results/stdout.log"],
        },
    };
    assert.deepEqual(testOutcome([cell]), {
        kind: "failed", messages: [diagnostic.message], output: [
            "local-desktop · main · failed · PT0.03S · distance-main",
            "sarga-test-matrix · file:///workspace/Distance/results/matrix.json",
            "Passed · distance-is-finite ",
            "Failed · distance-is-correct Expected 2.5m, observed 25m.",
            "Log · file:///workspace/Distance/results/stdout.log",
            "ASSERTION_FAILED: Expected 2.5m, observed 25m.",
        ],
    });
});

test("keeps measured failures distinct from task errors and passed or cancelled cells", () => {
    const passed = { ...distance, status: "passed", duration: undefined };
    const cancelled = { ...distance, status: "cancelled", duration: undefined, taskPhase: OperationPhase.Cancelled };
    const taskFailed = { ...distance, status: "skipped", duration: undefined, taskPhase: OperationPhase.Failed };
    assert.deepEqual(testOutcome([passed]), { kind: "passed", output: ["local-desktop · passed"] });
    assert.deepEqual(testOutcome([passed, taskFailed]), {
        kind: "errored", message: "The test task failed before reporting an assertion result.",
        output: ["local-desktop · passed", "local-desktop · skipped"],
    });
    assert.deepEqual(testOutcome([passed, cancelled]), {
        kind: "skipped", output: ["local-desktop · passed", "local-desktop · cancelled"],
    });
    assert.deepEqual(testOutcome([]), { kind: "skipped", output: [] });
    const failed = testOutcome([taskFailed, distance]);
    assert.equal(failed.kind, "failed");
    assert.deepEqual(failed.messages, ["Failed on local-desktop"]);
});

test("uses the exact destination-scoped revision for the selected Unreal entry and role", () => {
    const sourceAction: BuildAction = {
        id: "unreal-package-course", variant: "development", roles: ["editor"],
        platform: "macos", architecture: "arm64", profile: "desktop", toolchain: "course-editor-existing-baseline",
        inputRevision: "e7a4e5ba8bc1c8e784b6403da6b863c443f43f10d56e34e9173c5dc04501b108",
        stages: ["cook", "stage", "package"], prerequisites: [], selectionFingerprint: "course-unbound-review",
        native: {
            engine: "unreal", engineBaseline: "unreal-5.8.4-58902052", role: "editor",
            toolchainRevision: "course-editor-existing-baseline", entryIds: [":course-play"], inputIds: ["project"],
        },
    };
    const bound = {
        ...sourceAction, inputRevision: "e763263be230f8bbf451bf052bcc7276903c2ac5aa53452fae98a13e5e4909dd",
        selectionFingerprint: "course-macos-package-review",
    };
    const desktop: RunDestination = {
        id: "desktop-packaged", kind: "native", platform: "macos", version: "5.8.4", architecture: "arm64",
        capabilities: { available: ["run"], unavailable: {}, revision: "desktop-package" },
        launchFormats: ["sarga.artifact.uri"], readiness: [], acceptsArguments: true, prerequisites: [],
    };
    const inputs = { role: "editor", entry: ":course-play" };
    assert.ok(matchesLaunchBuild(bound, desktop, inputs, sourceAction));
    assert.equal(matchesLaunchBuild(bound, desktop, { ...inputs, role: "server" }, sourceAction), false);
    assert.equal(matchesLaunchBuild(bound, desktop, { ...inputs, entry: ":course-spectate" }, sourceAction), false);
    assert.equal(matchesLaunchBuild({ ...bound, variant: "shipping" }, desktop, inputs, sourceAction), false);
    assert.equal(matchesLaunchBuild({ ...bound, id: "unreal-generate-course" }, desktop, inputs, sourceAction), false);
    assert.equal(matchesLaunchBuild({ ...bound, native: undefined, id: "compile" }, desktop, inputs), false);
    assert.equal(matchesLaunchBuild({ ...bound, native: undefined, id: "plan-archive" }, desktop, inputs), false);
    const local = { ...desktop, id: "local-desktop", launchFormats: ["sarga-plan-archive"] };
    assert.ok(matchesLaunchBuild({ ...bound, native: undefined, id: "plan-archive" }, local, inputs));
});

test("accepts only a saved build for the selected target, entry and role", () => {
    const select = { label: "Course editor", role: "editor", entryId: ":course-play", requiresGradlePreparation: false };
    const saved = {
        target, uri: "file:///workspace/Course/build/Course.zip", identity: "course-package-digest",
        receiptId: "course-package-receipt", format: "sarga.artifact.uri",
        launch: { entries: [":course-play", ":course-spectate"], roles: ["editor"], variant: "development", profile: "desktop" },
    };
    assert.ok(matchesSavedLaunch(saved, target, select));
    assert.equal(matchesSavedLaunch(saved, target, { ...select, entryId: ":course-demo" }), false);
    assert.equal(matchesSavedLaunch(saved, target, { ...select, role: "server" }), false);
    assert.equal(matchesSavedLaunch(saved, { ...target, workspace: { ...target.workspace, revision: 4 } }, select), false);
    assert.equal(matchesSavedLaunch({ ...saved, launch: undefined }, target, select), false);
    assert.equal(matchesSavedLaunch({ ...saved, launch: undefined, receiptId: undefined, format: "splan" }, target, select), false);
    assert.ok(matchesSavedLaunch({ ...saved, launch: undefined, receiptId: undefined, format: "splan" }, target));
    assert.equal(selectRole(select, ["editor", "server"]), "editor");
    assert.throws(() => selectRole(select, ["server"]), /does not declare the selected Sarga role/u);
    assert.equal(selectRole({ ...select, role: undefined }, ["server"]), "server");
    assert.equal(selectRole({ ...select, role: undefined }, ["editor", "server"]), undefined);
    assert.equal(runDestinationKey(target), runDestinationKey({ ...target, workspace: { ...target.workspace, revision: 4 } }));
    assert.notEqual(runDestinationKey(target), runDestinationKey({ ...target, module: ":review" }));
});

test("uses the SDK entry, role and source pin when populating native Run and Debug", () => {
    const declaration = "class CoursePlan";
    const source = pinRunSource("file:///workspace/Course/src/main/sarga/example/Course.sarga",
        declaration, { start: 6, end: 6 });
    const selection = { workspace: target.workspace, subject: { source: {
        uri: source.uri, range: source.range, version: 2,
    } } };
    const candidate = {
        label: ":course-play · editor", target, entryId: ":course-play", role: "editor", requiresGradlePreparation: false,
    };
    const context = {
        scope: { workspace: target.workspace },
        actions: [
            { id: "game.run", label: "Run Game", candidates: [candidate] },
            { id: "game.debug", label: "Debug Game", candidates: [candidate,
                { ...candidate, role: "server", diagnostic: { code: "sdk.unavailable", message: "No debugger", severity: "error" } }] },
            { id: "build.target", label: "Build Target", candidates: [candidate] },
        ],
    };
    const run = runEntries(context, selection, "run", source);
    const debug = runEntries(context, selection, "debug", source);
    assert.equal(run.length, 1);
    assert.equal(debug.length, 1);
    assert.equal(run[0].invocation.action.id, "game.run");
    assert.equal(debug[0].invocation.action.id, "game.debug");
    assert.equal(run[0].invocation.candidate, candidate);
    const saved = run[0].reference;
    assert.deepEqual(saved.source, source);
    assert.equal(saved.role, "editor");
    assert.ok(sameRunEntry(saved, { ...saved, source: { ...source, digest: sourceDigest("class CoursePlan // revised") } }));
    assert.equal(sameRunEntry(saved, { ...saved, entry: ":course-spectate" }), false);
    assert.equal(sameRunEntry(saved, { ...saved, role: "server" }), false);
    assert.equal(sameRunEntry(saved, { ...saved, root: "file:///workspace/AnotherCourse" }), false);
    assert.equal(sameRunEntry({ ...saved, variant: "development" }, { ...saved, variant: "shipping" }), false);
    assert.equal(sameRunEntry(
        { ...saved, buildEnvironment: { platform: "macos", architecture: "arm64", profile: "editor", toolchain: "unreal" } },
        { ...saved, buildEnvironment: { platform: "windows", architecture: "x64", profile: "editor", toolchain: "unreal" } }), false);

});

test("keeps a contextual source action tied to the captured document, revision and caret", () => {
    const source = {
        uri: "file:///workspace/Course/src/main/sarga/example/Course.sarga", version: 3,
        range: { start: 17, end: 17 },
    };
    assert.equal(isCurrentActionSource(undefined, source), true);
    assert.equal(isCurrentActionSource(source, { ...source, range: { ...source.range } }), true);
    assert.equal(isCurrentActionSource(source, undefined), false);
    assert.equal(isCurrentActionSource(source, { ...source, uri: source.uri.replace("Course.sarga", "Support.sarga") }), false);
    assert.equal(isCurrentActionSource(source, { ...source, version: 4 }), false);
    assert.equal(isCurrentActionSource(source, { ...source, range: { start: 16, end: 17 } }), false);
    assert.equal(isCurrentActionSource(source, { ...source, range: { start: 17, end: 18 } }), false);
    assert.equal(isCurrentActionSource(source, { ...source, range: { start: 18, end: 18 } }), false);
});

test("keeps plan and operation entry choices in the requested run or debug mode", () => {
    const selection: ActionContextSelection = { workspace: target.workspace, subject: { target } };
    const build: BuildAction = {
        id: "plan-archive", variant: "development", roles: ["main"],
        platform: "macos", architecture: "arm64", profile: "desktop", toolchain: "verified-jdk",
        inputRevision: "beacon-source-reviewed", stages: ["compile"], prerequisites: [],
        selectionFingerprint: "beacon-plan-review",
    };
    const plan: ContextualActionCandidate = {
        label: "Preview the course plan", target, entryId: ":course-preview", role: "main",
        buildAction: build, requiresGradlePreparation: false,
    };
    const operation: ContextualActionCandidate = {
        label: "Render the preview frame", target, entryId: ":render-preview",
        requiresGradlePreparation: false,
    };
    const issue = { code: "sdk.unavailable", message: "Editor target requires setup", severity: "error" };
    const context: ActionContextResult = {
        scope: { workspace: target.workspace },
        actions: [
            { id: "source.build-run-entry", label: "Build and Run This Entry", candidates: [
                plan, { ...plan, target: undefined }, { ...plan, entryId: undefined },
            ] },
            { id: "source.debug-entry", label: "Debug This Entry", candidates: [plan] },
            { id: "source.run-declared-operation", label: "Run Declared Operation", candidates: [operation] },
            { id: "game.run", label: "Run Game", candidates: [plan], diagnostic: issue },
        ],
    };
    const run = runEntries(context, selection, "run");
    const debug = runEntries(context, selection, "debug");
    assert.deepEqual(run.map(choice => [choice.reference.family, choice.reference.entry]), [
        ["plan", ":course-preview"], ["operation", ":render-preview"],
    ]);
    assert.deepEqual(run[0].reference.buildEnvironment, {
        platform: build.platform, architecture: build.architecture, profile: build.profile, toolchain: build.toolchain,
    });
    assert.equal(run[0].reference.action, build.id);
    assert.equal(run[0].reference.variant, build.variant);
    assert.equal(run[1].reference.buildEnvironment, undefined);
    assert.deepEqual(debug.map(choice => choice.invocation.action.id), ["source.debug-entry"]);
    assert.equal(debug[0].invocation.selection, selection);
    assert.equal(debug[0].invocation.scope, context.scope);
});

test("saved entry reconciliation checks the owning module, route and native build action", () => {
    const reference = {
        root: target.workspace.root, module: ":level", target: target.target, entry: ":course-play",
        role: "editor", action: "unreal-package-course", variant: "development", family: "game" as const,
        buildEnvironment: { platform: "macos", architecture: "arm64", profile: "editor", toolchain: "unreal" },
    };
    assert.ok(sameRunEntry(reference, { ...reference, buildEnvironment: { ...reference.buildEnvironment } }));
    for (const change of [
        { module: ":menu" },
        { target: "lighting" },
        { family: "plan" as const },
        { action: "unreal-compile-course" },
        { buildEnvironment: { ...reference.buildEnvironment, profile: "standalone" } },
    ]) {
        assert.equal(sameRunEntry(reference, { ...reference, ...change }), false);
    }
});

test("rechecks the reviewed input revision when choosing a local plan launch", () => {
    const reviewed: BuildAction = {
        id: "plan-archive", variant: "development", roles: ["main", "server"],
        platform: "macos", architecture: "arm64", profile: "desktop", toolchain: "verified-jdk",
        inputRevision: "beacon-source-reviewed", stages: ["compile"], prerequisites: [],
        selectionFingerprint: "beacon-plan-review",
    };
    const local: RunDestination = {
        id: "local-desktop", kind: "local-desktop", platform: "macos", version: "21", architecture: "arm64",
        capabilities: { available: ["run"], unavailable: {}, revision: "desktop-jvm-21" },
        launchFormats: ["sarga-plan-archive"], readiness: [], acceptsArguments: true, prerequisites: [],
    };
    const bound = { ...reviewed, selectionFingerprint: "beacon-plan-destination-review" };
    assert.ok(matchesLaunchBuild(bound, local, { role: "server" }, reviewed));
    assert.equal(matchesLaunchBuild(bound, local, { role: "editor" }, reviewed), false);
    assert.equal(matchesLaunchBuild({ ...bound, inputRevision: "beacon-source-edited" }, local, { role: "server" }, reviewed), false);
    assert.equal(selectRole({ label: "Server role", role: "server", requiresGradlePreparation: false }), "server");
});

test("keeps each SDK launch argument verbatim, including an argument containing spaces", () => {
    assert.deepEqual(parseRunArguments('["-log","-saveDir=Course Saves",""]'), ["-log", "-saveDir=Course Saves", ""]);
    assert.deepEqual(parseRunArguments("[]"), []);
    assert.equal(parseRunArguments("-log -windowed"), undefined);
    assert.equal(parseRunArguments('["-log",1]'), undefined);
    assert.equal(parseRunArguments('{"args":["-log"]}'), undefined);
});

test("relocates a saved source selection only when the original authored anchor is unique", () => {
    const original = 'package example\r\nclass LotusBandPlan : LotusPlanEntry("band")\r\n';
    const start = original.indexOf("LotusBandPlan");
    const pin = pinRunSource("file:///workspace/LotusRing/LotusRingModel.sarga",
        original, { start, end: start + "LotusBandPlan".length });
    assert.deepEqual(restoreRunRange(pin, original), pin.range);
    const prefix = "// New production note\r\n";
    assert.deepEqual(restoreRunRange(pin, prefix + original), {
        start: pin.range.start + prefix.length, end: pin.range.end + prefix.length,
    });
    assert.equal(restoreRunRange(pin, original.replace("LotusBandPlan", "DifferentPlan")), undefined);
    assert.equal(restoreRunRange(pin, original + original), undefined);
});
