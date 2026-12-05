import { strict as assert } from "node:assert";
import { setTimeout as delay } from "node:timers/promises";
import * as vscode from "vscode";
import type {
    ArtefactView, AssetRecipe, AssetView, MediaHandoffPlan, MediaRenderChoice, MediaView,
    PipelineEntry, PipelineGraph, PipelineRun, RenderResult, StoryboardAction, StoryboardView,
} from "../src/CreativeProtocol";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import type { ArtefactRef, ArtefactSummary, Diagnostic, Page, TargetRef } from "../src/SargaProtocol";
import { VsCodeCreativeViews } from "../src/VsCodeCreativeViews";
import { sdkReviews, type ReviewReply } from "./SdkReviewFixture";
import { chooseDialogButton, chooseQuickPickItem, dismissQuickInput, fillInputBox } from "./WorkbenchSelection";

export async function verifyCreativeReviews(root: vscode.Uri, portFile: string): Promise<void> {
    const target: TargetRef = {
        workspace: { id: "course-creative", root: root.toString(), revision: 1 },
        module: ":", target: "course", sdk: "sarga", graphFingerprint: "course-creative-graph-1", dialect: "KOTLIN",
    };
    const mesh = receipt(target, "beacon-mesh.fbx", "sarga.interchange.fbx", "beacon-mesh");
    const content = receipt(target, "beacon-content.json", "sarga.unreal.content", "beacon-content");
    await verifyArtefactProjection(target, portFile, content);
    await verifyPipeline(target, portFile, mesh, content);
    await verifyAsset(target, portFile, mesh, content);
    await verifyStoryboard(target, portFile);
    await verifyMedia(target, portFile);
    await verifyCancelledTargetSelection(target);
}

async function verifyCancelledTargetSelection(target: TargetRef) {
    const sdk = sdkReviews(target, []);
    const views = new ReadOnlyViews();
    const bindings = new VsCodeCreativeViews({ activeTarget: async () => undefined }, sdk.requests, views).bind();
    const existing = vscode.window.tabGroups.all.flatMap(group => group.tabs).map(tab => tab.label);
    try {
        for (const command of ["inspectArtefact", "viewPipeline", "runPipeline", "inspectAsset", "convertAsset",
            "openStoryboard", "runStoryboard", "previewMedia", "renderMedia", "openNative"]) {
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
        await chooseQuickPickItem(portFile, "Saved Sarga artefact", "course.splan");
        await chooseQuickPickItem(portFile, "Inspect saved SDK receipt", "Public JVM API");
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
}

async function verifyPipeline(target: TargetRef, portFile: string, mesh: ArtefactRef, content: ArtefactRef) {
    const pipeline = receipt(target, "course-content.splan", "sarga-plan-archive", "course-content");
    const entry: PipelineEntry = { id: ":course-content", name: "Course content", runnable: true, revision: "pipeline-1", ref: pipeline };
    const graph: PipelineGraph = {
        revision: "course-content-graph-1", inputRevision: "course-inputs-1", resolved: true, profile: "desktop",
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
    await withReviews(target, [
        { method: "sarga/pipelines/discover", input: { target, term: undefined }, grantAction: "pipeline.discover", result: page([entry]) },
        { method: "sarga/pipelines/graph", input: graphSelection, grantAction: "pipeline.inspect", result: graph },
        artefacts(target, [staleInput, currentInput]),
        { method: "sarga/pipelines/run", input: { ...graphSelection, stageId: "import-beacon",
            graphRevision: graph.revision, inputBindings: { asset: mesh } }, grantAction: "pipeline.stage", result: run },
        { method: "sarga/artefacts/open", input: content, result: opened(content, "Saved Unreal asset") },
    ], async () => {
        const command = vscode.commands.executeCommand("sarga.runPipeline");
        await chooseDialogButton(portFile, "Read the SDK pipeline catalogue?", "Approve");
        await chooseQuickPickItem(portFile, "Sarga pipeline", entry.name);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await chooseQuickPickItem(portFile, "Pipeline scope", "Import Beacon");
        await chooseQuickPickItem(portFile, "Saved input for asset", mesh.format);
        await chooseDialogButton(portFile, "Run this pipeline selection?", "Approve");
        await chooseQuickPickItem(portFile, "Open pipeline stage receipt", "import-beacon · content");
        await command;
        assert.ok(vscode.window.tabGroups.all.flatMap(group => group.tabs).some(tab => tab.label === entry.name));
        await expectEvidence("Saved Unreal asset", content.identity);
    });

    const changed = { ...currentInput, metadata: { ...currentInput.metadata, workflowGraphRevision: "previous-graph" } };
    const preview = { ...graph, diagnostics: [{ code: "MISSING_UPSTREAM_RECEIPT", severity: "warning",
        message: "Export Beacon for this graph revision before importing it." }] };
    await withReviews(target, [
        { method: "sarga/pipelines/discover", input: { target, term: undefined }, grantAction: "pipeline.discover", result: page([entry]) },
        { method: "sarga/pipelines/graph", input: graphSelection, grantAction: "pipeline.inspect", result: preview },
        artefacts(target, [changed]),
    ], async () => {
        const command = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.runPipeline")),
            /Run export-mesh to save a matching receipt for asset/u);
        await chooseDialogButton(portFile, "Read the SDK pipeline catalogue?", "Approve");
        await chooseQuickPickItem(portFile, "Sarga pipeline", entry.name);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await chooseQuickPickItem(portFile, "Pipeline scope", "Import Beacon");
        await command;
    });

    const authored: PipelineGraph = {
        revision: "course-authored", resolved: false, diagnostics: [], dependencies: {},
        nodes: [{ id: "export-mesh", label: "Export Beacon", inputTypes: {}, outputTypes: { mesh: mesh.format },
            destination: "blender", parameterTypes: { collection: "text" } }],
        handoffs: [],
    };
    const registered = { ...entry, ref: pipeline, runnable: false };
    const query = { ...graphSelection, registration: registered };
    const discovery = { method: "sarga/pipelines/discover", input: { target, term: undefined },
        grantAction: "pipeline.discover", result: page([registered]) };
    const open = { method: "sarga/pipelines/graph", input: query, grantAction: "pipeline.inspect", result: authored };
    await withReviews(target, [discovery, open, discovery, open], async () => {
        const view = vscode.commands.executeCommand("sarga.viewPipeline");
        await chooseDialogButton(portFile, "Read the SDK pipeline catalogue?", "Approve");
        await chooseQuickPickItem(portFile, "Sarga pipeline", entry.name);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await view;
        await expectTab(entry.name);

        const unsupported = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.runPipeline")), /no runnable pipeline/u);
        await chooseDialogButton(portFile, "Read the SDK pipeline catalogue?", "Approve");
        await chooseQuickPickItem(portFile, "Sarga pipeline", entry.name);
        await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        await unsupported;
    });

    const linked: AssetView = {
        asset: mesh, metadata: { ...currentInput.metadata, name: "Beacon mesh", workflowOutputId: "asset", nativeAsset: "true" },
        dependencies: [], usedBy: [], variants: [], previews: [], settings: {}, diagnostics: [],
    };
    const imported = graph.nodes[1];
    assert.ok(imported.sdkStage);
    const typed = imported.sdkStage;
    const linkedGraph: PipelineGraph = { ...graph, handoffs: [{ ...graph.handoffs[0], fromSlot: "asset" }],
        nodes: [{ ...graph.nodes[0], outputTypes: { asset: mesh.format } }, {
        ...imported, sdkStage: { ...typed, inputs: [
            { ...typed.inputs[0], producer: { kind: "stage", identity: "export-mesh", outputId: "asset" } },
        ] },
    }] };
    const conflicting = { ...linked.asset, identity: "replaced-mesh-digest" };
    const search = { method: "sarga/assets/search", input: { target, text: "Beacon mesh", locations: [], cursor: undefined },
        result: page([linked]) };
    const inspect = { method: "sarga/assets/inspect", input: mesh, result: linked };
    const linkedDiscovery = { method: "sarga/pipelines/discover", input: { target, term: entry.id },
        grantAction: "pipeline.discover", result: page([entry]) };
    const linkedOpen = { method: "sarga/pipelines/graph", input: graphSelection, grantAction: "pipeline.inspect", result: linkedGraph };
    await withReviews(target, [
        search, inspect, linkedDiscovery,
        { ...linkedOpen, result: { ...linkedGraph, revision: "changed-graph" } },
        search, inspect, linkedDiscovery, linkedOpen,
        artefacts(target, [{ ref: conflicting, metadata: linked.metadata }]),
        search, inspect, linkedDiscovery, linkedOpen,
        artefacts(target, [{ ref: mesh, metadata: linked.metadata }]),
    ], async () => {
        const selectLinkedAsset = async () => {
            await enter(portFile, "Search Sarga assets", "Beacon mesh");
            await chooseQuickPickItem(portFile, "Sarga asset", linked.metadata.name);
            await chooseDialogButton(portFile, "Read the SDK pipeline catalogue?", "Approve");
            await chooseDialogButton(portFile, "Open the selected pipeline graph?", "Approve");
        };
        const changedGraph = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.convertAsset")),
            /no current Unreal import or reimport stage/u);
        await selectLinkedAsset();
        await changedGraph;

        const changedReceipt = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.convertAsset")),
            /selected asset receipt changed/u);
        await selectLinkedAsset();
        await chooseQuickPickItem(portFile, "Unreal asset stage", "Import · Import Beacon");
        await changedReceipt;

        const cancel = vscode.commands.executeCommand("sarga.convertAsset");
        await selectLinkedAsset();
        await chooseQuickPickItem(portFile, "Unreal asset stage", "Import · Import Beacon");
        await chooseDialogButton(portFile, "Run this pipeline selection?", "Cancel");
        await cancel;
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
    const search = { target, text: "Beacon", locations: [] };
    await withReviews(target, [
        { method: "sarga/assets/search", input: { ...search, cursor: undefined }, result: page([], "asset-next") },
        { method: "sarga/assets/search", input: { ...search, cursor: "asset-next" }, result: page([asset]) },
        { method: "sarga/assets/inspect", input: content, result: asset },
        { method: "sarga/assets/convert", input: { source: content, target, recipe: recipe.id, reviewedRecipe: recipe },
            grantAction: "asset.convert", result: converted },
    ], async () => {
        const command = vscode.commands.executeCommand("sarga.convertAsset");
        await enter(portFile, "Search Sarga assets", "Beacon");
        await chooseQuickPickItem(portFile, "Sarga asset", "Beacon");
        await chooseQuickPickItem(portFile, "SDK asset recipe", recipe.id);
        await chooseDialogButton(portFile, "Apply this SDK asset recipe?", "Approve");
        await command;
        await expectEvidence(converted.asset.identity, "Some dependency revisions are unavailable.",
            "The SDK returned a partial derived output inventory.", "collision: preserve");
    });

    const location = vscode.Uri.parse(content.uri);
    const atLocation = { ...search, locations: [location.toString()] };
    await withReviews(target, [
        { method: "sarga/assets/search", input: { ...atLocation, cursor: undefined }, result: page([asset], "changed") },
        { method: "sarga/assets/search", input: { ...atLocation, cursor: "changed" },
            result: { ...page([asset]), revision: "new-asset-inventory" } },
        { method: "sarga/assets/search", input: { ...search, cursor: undefined }, result: page([asset]) },
        { method: "sarga/assets/inspect", input: content, result: { ...asset, recipes: [asset.recipes![0]] } },
    ], async () => {
        const inspect = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.inspectAsset", location)),
            /asset inventory changed/u);
        await enter(portFile, "Search Sarga assets", "Beacon");
        await inspect;

        const convert = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.convertAsset")),
            /Register the Unreal editor/u);
        await enter(portFile, "Search Sarga assets", "Beacon");
        await chooseQuickPickItem(portFile, "Sarga asset", "Beacon");
        await convert;
        await expectEvidence(content.identity);
    });
}

async function verifyStoryboard(target: TargetRef, portFile: string) {
    const ref = receipt(target, "arrival.json", "sdk-storyboard", "arrival-board");
    const shot = { id: "arrival", title: "Arrival shot", annotations: ["Establish the beacon"], cues: [], media: [],
        resolvedRange: { start: 4, endExclusive: 12 }, resolvedCues: [{ cueId: "entrance", trackId: "action", tick: 8 }] };
    const board: StoryboardView = { board: ref, title: "Arrival", revision: "arrival-1", shots: [shot], diagnostics: [], outputs: [],
        groups: [{ id: "sequence", title: "Arrival sequence", entries: [shot.id] }], timing: { clock: { ticksPerSecond: 24, originTick: 0 } } };
    const action: StoryboardAction = {
        id: "unreal-cutscene", revision: "arrival-action-1", boardRevision: board.revision, shotId: shot.id,
        profile: "desktop", producingTarget: ":arrival", prerequisites: [],
        review: { planId: "arrival-produce", planRevision: "arrival-plan-1", shotIds: [shot.id], entryIds: ["arrival-entry"],
            sequenceId: "arrival-sequence" },
    };
    const preview = receipt(target, "arrival-cutscene", "unreal.storyboard.media", "arrival-cutscene");
    await withReviews(target, [
        { method: "sarga/storyboards/list", input: { target, cursor: undefined }, result: page([board]) },
        { method: "sarga/storyboards/open", input: ref, result: board },
        { method: "sarga/storyboards/actions", input: { board: ref, shotId: shot.id }, result: [action] },
        { method: "sarga/storyboards/produce", input: { board: ref, action }, grantAction: "storyboard.run",
            result: [preview], progress: [preview] },
    ], async () => {
        const command = vscode.commands.executeCommand("sarga.runStoryboard");
        await chooseQuickPickItem(portFile, "Sarga storyboard", board.title);
        await chooseQuickPickItem(portFile, "Storyboard production scope", shot.title);
        await chooseQuickPickItem(portFile, "SDK storyboard action", action.id);
        await chooseDialogButton(portFile, "Produce the selected storyboard output?", "Approve");
        await command;
        const text = await expectEvidence(preview.uri);
        assert.equal(text.split(preview.uri).length - 1, 1, "The same progress and completion receipt should appear once.");
    });

    const video = receipt(target, "arrival.mp4", "video/mp4", "arrival-animatic");
    const still = receipt(target, "arrival.png", "png", "arrival-still");
    const cueShot = { ...shot, start: "PT0.25S", length: "PT0.5S", media: [video, still], cueTiming: ["Entrance at 8"] };
    const resolved = { ...board, shots: [cueShot], outputs: [video, still], groups: [
        { id: "episode", title: "Episode 1", entries: [] },
        { id: "sequence", title: "Arrival sequence", parent: "episode", entries: [shot.id] },
    ] };
    const view: MediaView = { source: video, kind: "video", duration: "PT0.5S", metadata: {}, settings: {},
        capabilities: { available: [], unavailable: {}, revision: "arrival-media" }, variants: [still], diagnostics: [] };
    const discover = { method: "sarga/storyboards/list", input: { target, cursor: undefined }, result: page([resolved]) };
    const open = { method: "sarga/storyboards/open", input: ref, result: resolved };
    const noRecipe = { method: "sarga/storyboards/actions", input: { board: ref, shotId: undefined }, result: [{
        ...action, prerequisites: [{ code: "UNREAL_SEQUENCE_REQUIRED", severity: "error", message: "Select a saved Unreal sequence." }],
    }] };
    await withReviews(target, [
        { ...discover, result: page([], "arrival-page") },
        { ...discover, input: { target, cursor: "arrival-page" } },
        open,
        { method: "sarga/storyboards/shotPreview", input: { board: ref, id: shot.id, media: video, time: cueShot.start }, result: view },
        discover, open,
        { method: "sarga/media/preview", input: { target, source: video }, result: view },
        discover, open, noRecipe,
        discover, open,
    ], async () => {
        const shotPreview = vscode.commands.executeCommand("sarga.openStoryboard");
        await chooseQuickPickItem(portFile, "Sarga storyboard", board.title);
        await chooseQuickPickItem(portFile, "Preview a storyboard", shot.title);
        await chooseQuickPickItem(portFile, "Exact Sarga output", video.format);
        await shotPreview;
        await expectTab(shot.title);

        const boardPreview = vscode.commands.executeCommand("sarga.openStoryboard");
        await chooseQuickPickItem(portFile, "Sarga storyboard", board.title);
        await chooseQuickPickItem(portFile, "Preview a storyboard", "Whole-board outputs");
        await chooseQuickPickItem(portFile, "Exact Sarga output", video.format);
        await boardPreview;
        await expectTab(board.title);

        const unavailable = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.runStoryboard")), /saved Unreal sequence/u);
        await chooseQuickPickItem(portFile, "Sarga storyboard", board.title);
        await chooseQuickPickItem(portFile, "Storyboard production scope", "Whole board");
        await unavailable;

        const cancel = vscode.commands.executeCommand("sarga.openStoryboard");
        await chooseQuickPickItem(portFile, "Sarga storyboard", board.title);
        await dismissQuickInput(portFile, "Preview a storyboard");
        await cancel;
    });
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
    const view: MediaView = { source: output, kind: "image", profile: choice.profile,
        capabilities: { available: [], unavailable: {}, revision: "beacon-media-1" },
        metadata: { pass: frame.pass }, settings: { productId: frame.product }, variants: [], diagnostics: [] };
    const handoff: MediaHandoffPlan = {
        selection: { source: output, frame }, format: "PNG",
        tools: [{ id: "blender", profile: choice.profile, revision: choice.profileRevision }], prerequisites: [],
        review: { planId: "beacon-open-frame", planRevision: "beacon-open-1" },
    };
    await withReviews(target, [
        artefacts(target, [{ ref: scene, metadata: { availability: "current" } }]),
        { method: "sarga/media/renderOptions", input: { target, source: scene }, result: [choice] },
        { method: "sarga/media/renderOptions", input: selection, result: [reviewed] },
        { method: "sarga/media/render", input: { ...selection, renderChoice: reviewed, variant: choice.pass, profile: choice.profile },
            grantAction: "media.render", result },
        artefacts(target, [{ ref: output, metadata: {} }]),
        { method: "sarga/media/preview", input: { target, source: output }, result: view },
        { method: "sarga/media/handoffPlan", input: { source: output, frame }, result: handoff },
        { method: "sarga/media/handoffOpen", input: { plan: handoff }, grantAction: "media.open-native", result: "Opened Beacon frame 8" },
    ], async () => {
        const render = vscode.commands.executeCommand("sarga.renderMedia");
        await chooseQuickPickItem(portFile, "Exact Sarga output", scene.format);
        await chooseQuickPickItem(portFile, "Sarga render product and profile", "main");
        await enter(portFile, "Render frame range", "8:9");
        await chooseDialogButton(portFile, "Render the selected range?", "Approve");
        await render;
        await expectEvidence(output.uri, "8–9 · rendered");

        const open = vscode.commands.executeCommand("sarga.openNative");
        await chooseQuickPickItem(portFile, "Exact Sarga output", output.format);
        await chooseQuickPickItem(portFile, "Native Sarga tool", "Media");
        await enter(portFile, "Saved frame", "8");
        await chooseDialogButton(portFile, `Open PNG in blender (${choice.profile})?`, "Approve");
        await open;
        await expectEvidence("blender", "Opened Beacon frame 8");
    });

    const unavailable: Diagnostic = { code: "RENDER_FRAME_LOST", severity: "error", message: "The renderer lost frame 9.",
        sourceLocation: { file: "Beacon.sarga", line: 42, column: 8 }, logReferences: ["blender-review.log"] };
    const partial: RenderResult = { ...result, missingFrames: [9], frameOutcomes: [], diagnostics: [unavailable] };
    const legacyChoice = { ...choice, product: undefined, ranges: [{ unit: "frames" as const, start: 5, endExclusive: 10 }] };
    const selected = { ...selection, renderChoice: legacyChoice };
    const admitted = { ...legacyChoice, review: reviewed.review };
    await withReviews(target, [
        artefacts(target, [{ ref: scene, metadata: {} }]),
        { method: "sarga/media/renderOptions", input: { target, source: scene }, result: [legacyChoice] },
        { method: "sarga/media/renderOptions", input: selected, result: [admitted] },
        { method: "sarga/media/render", input: { ...selected, renderChoice: admitted, variant: choice.pass, profile: choice.profile },
            grantAction: "media.render", result: undefined, snapshot: partial, failure: new Error(unavailable.message) },
        artefacts(target, [{ ref: output, metadata: {} }]),
        { method: "sarga/media/preview", input: { target, source: output }, result: { ...view, profile: undefined } },
    ], async () => {
        const render = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.renderMedia")), /lost frame 9/u);
        await chooseQuickPickItem(portFile, "Exact Sarga output", scene.format);
        await chooseQuickPickItem(portFile, "Sarga render product and profile", "beauty");
        await enter(portFile, "Render frame range", "8:9");
        await chooseDialogButton(portFile, "Render the selected range?", "Approve");
        await render;
        await expectEvidence("Frame outcomes: 9", unavailable.message, "At Beacon.sarga:42:8", "Native log · blender-review.log");

        const preview = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.previewMedia")), /saved render profile/u);
        await chooseQuickPickItem(portFile, "Exact Sarga output", output.format);
        await preview;
    });

    const currentFrame = receipt(target, "beacon-frame-8.png", "png", "beacon-frame-8");
    const imageUri = vscode.Uri.parse(currentFrame.uri);
    const image = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGMQaFgAAAHUATFEKli4AAAAAElFTkSuQmCC";
    await vscode.workspace.fs.writeFile(imageUri, Buffer.from(image, "base64"));
    try {
        await withReviews(target, [
            artefacts(target, [{ ref: { ...output, receiptId: "old-render" }, metadata: { availability: "stale" } },
                { ref: output, metadata: { availability: "current" } }]),
            { method: "sarga/media/preview", input: { target, source: output }, result: view },
            { method: "sarga/media/preview", input: { target, source: output, savedFrame: frame },
                result: { ...view, resource: imageUri.toString(), variants: [currentFrame] } },
        ], async () => {
            const preview = vscode.commands.executeCommand("sarga.previewMedia");
            await chooseQuickPickItem(portFile, "Exact Sarga output", output.format);
            await enter(portFile, "Saved frame", "8");
            await preview;
            await expectTab("Sarga media");
        });
    } finally {
        await vscode.workspace.fs.delete(imageUri);
    }

    const listScene = artefacts(target, [{ ref: scene, metadata: {} }]);
    const listOptions = { method: "sarga/media/renderOptions", input: { target, source: scene } };
    await withReviews(target, [
        listScene, { ...listOptions, result: [{ ...choice, prerequisites: [{ severity: "error", code: "RENDERER_REQUIRED",
            message: "Verify the Blender renderer profile." }] }] },
        listScene, { ...listOptions, result: [choice] },
        listScene, { ...listOptions, result: [choice] },
        { method: "sarga/media/renderOptions", input: selection, result: [choice] },
        artefacts(target, [{ ref: output, metadata: {} }]),
        { method: "sarga/media/preview", input: { target, source: output }, result: view },
        { method: "sarga/media/handoffPlan", input: { source: output, frame },
            result: { ...handoff, tools: [], review: undefined, prerequisites: [{ severity: "error", code: "BLENDER_NOT_VERIFIED",
                message: "No verified Blender installation can open this frame." }] } },
    ], async () => {
        const unavailable = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.renderMedia")), /Verify the Blender renderer profile/u);
        await chooseQuickPickItem(portFile, "Exact Sarga output", scene.format);
        await unavailable;

        const cancel = vscode.commands.executeCommand("sarga.renderMedia");
        await chooseQuickPickItem(portFile, "Exact Sarga output", scene.format);
        await chooseQuickPickItem(portFile, "Sarga render product and profile", "main");
        await dismissQuickInput(portFile, "Render frame range");
        await cancel;

        const unreviewed = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.renderMedia")),
            /did not return a review for the selected interval/u);
        await chooseQuickPickItem(portFile, "Exact Sarga output", scene.format);
        await chooseQuickPickItem(portFile, "Sarga render product and profile", "main");
        await enter(portFile, "Render frame range", "8:9");
        await unreviewed;

        const unqualified = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.openNative")),
            /No verified Blender installation/u);
        await chooseQuickPickItem(portFile, "Exact Sarga output", output.format);
        await chooseQuickPickItem(portFile, "Native Sarga tool", "Media");
        await enter(portFile, "Saved frame", "8");
        await unqualified;
    });
}

async function expectTab(title: string): Promise<void> {
    for (let attempt = 0; attempt < 100; attempt++) {
        if (vscode.window.tabGroups.all.some(group => group.tabs.some(tab => tab.label === title))) return;
        await delay(50);
    }
    assert.fail(`The editor did not open "${title}".`);
}

async function withReviews(target: TargetRef, replies: readonly ReviewReply[], scenario: () => Promise<void>) {
    const sdk = sdkReviews(target, replies);
    const views = new ReadOnlyViews();
    const bindings = new VsCodeCreativeViews({ activeTarget: async () => target }, sdk.requests, views).bind();
    try {
        await scenario();
        sdk.verify();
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
