import { strict as assert } from "node:assert";
import { test } from "node:test";
import { linkedUnrealAssetPipeline, nativeAssetStages } from "../src/AssetPipeline";
import type { AssetRecipe, AssetView, PipelineGraph, PipelineSlot } from "../src/CreativeProtocol";
import type { ArtefactSummary, Page, TargetRef } from "../src/SargaProtocol";
import { readSavedArtefacts } from "../src/SavedArtefacts";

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
