import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import type { ArtefactView } from "../src/CreativeProtocol";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import type { ArtefactRef, Page, ArtefactSummary, RunRef, RuntimeObservation, TargetRef } from "../src/SargaProtocol";
import { VsCodeRuntimeInspection } from "../src/VsCodeRuntimeInspection";
import { chooseQuickPickItem } from "./WorkbenchSelection";

type Reply = { readonly method: string; readonly input: unknown; readonly result: unknown };

export async function verifyRuntimeInspection(root: vscode.Uri, portFile: string | undefined): Promise<void> {
    assert.ok(portFile, "The isolated workbench debugger port is required for runtime inspection.");
    const target: TargetRef = {
        workspace: { id: "course", root: root.toString(), revision: 3 },
        module: ":", target: "course", sdk: "sarga", graphFingerprint: "course-graph-3", dialect: "KOTLIN",
    };
    const build: ArtefactRef = {
        target, uri: vscode.Uri.joinPath(root, "course-package.json").toString(),
        identity: "course-standalone", format: "sarga.unreal.package", receiptId: "course-build",
    };
    const run: RunRef = {
        id: "course-desktop-run", build, role: "game", destinationId: "desktop-standalone", processId: "89126",
        nativeBinding: {
            buildFingerprint: "course-build-fingerprint", destinationId: "desktop-standalone",
            roleId: "game", worldId: "/Game/Course",
        },
        sdkReview: {
            hostSession: "course-host", hostGeneration: "course-generation", sdkRevision: "sdk-1fed10b9b415",
            graphRevision: target.graphFingerprint, planId: "course-plan", planRevision: "course-plan-2",
            buildFingerprint: "course-build-fingerprint",
        },
    };
    const views = new ReadOnlyViews();
    try {
        await verifySavedCapture(target, build, portFile, views);
        await verifyLiveCheckpoint(run, target, portFile, views);
        await verifyUnavailableCapture(run, target, views);
    } finally {
        views.dispose();
    }
}

async function verifySavedCapture(target: TargetRef, build: ArtefactRef, portFile: string, views: ReadOnlyViews) {
    const trace: ArtefactRef = { ...build, format: "sarga-runtime-trace", receiptId: "course-trace" };
    const other = { ...trace, receiptId: "stale-course-trace" };
    const list: Page<ArtefactSummary> = {
        revision: "course-receipts-2",
        items: [
            { ref: other, metadata: { availability: "stale" } },
            { ref: build, metadata: { availability: "current" } },
            { ref: trace, metadata: { availability: "current" } },
        ],
    };
    assert.ok(build.receiptId);
    const representation = "Course runtime trace · game · checkpoint 5";
    const opened: ArtefactView = {
        ref: trace, metadata: {}, entries: [], diagnostics: [], reconstructed: false,
        sources: [], dependencyReceiptIds: [build.receiptId], representation,
    };
    const sdk = replay([
        { method: "sarga/artefacts/list", input: { target, format: undefined, cursor: undefined }, result: list },
        { method: "sarga/artefacts/open", input: trace, result: opened },
    ]);
    const task = new VsCodeRuntimeInspection(sdk, views).show(undefined, target, false);
    await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Saved evidence");
    await chooseQuickPickItem(portFile, "Saved Sarga runtime receipt", "course-trace");
    await task;
    await assertActiveEvidence(representation);
    sdk.verify();

    const filtered = replay([{
        method: "sarga/artefacts/list", input: { target, format: undefined, cursor: undefined },
        result: { ...list, items: list.items.slice(0, 2) },
    }]);
    const rejected = assert.rejects(new VsCodeRuntimeInspection(filtered, views).show(undefined, target, false),
        /No saved SDK runtime captures/u);
    await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Saved evidence");
    await rejected;
    filtered.verify();
}

async function verifyLiveCheckpoint(run: RunRef, target: TargetRef, portFile: string, views: ReadOnlyViews) {
    const topics = ["boundary", "process", "source", "world", "entity", "visual", "gameplay", "replication"];
    const observation: RuntimeObservation = {
        mode: "live", sequence: 5, revision: "course-observation-5", world: "/Game/Course", profile: "local-jvm",
        gameRecords: [{ topic: "entity", ordinal: 1, entity: "Beacon", values: { visible: "true" } }],
    };
    const selected: RuntimeObservation = {
        ...observation, gameRecords: [{ topic: "visual", ordinal: 2, entity: "Beacon", values: { visible: "true" } }],
    };
    const sdk = replay([
        { method: "sarga/runtime/inspect", input: { run, topics, recordedReceiptId: undefined }, result: observation },
        { method: "sarga/runtime/inspect",
            input: { run, entity: "Beacon", topics, observedAt: 5, recordedReceiptId: undefined }, result: selected },
    ]);
    const task = new VsCodeRuntimeInspection(sdk, views).show(run, target, false);
    await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Live checkpoint");
    await chooseQuickPickItem(portFile, "Inspect an observed SDK entity", "Beacon");
    await task;
    await assertActiveEvidence(JSON.stringify(selected, null, 2));
    sdk.verify();
}

async function verifyUnavailableCapture(run: RunRef, target: TargetRef, views: ReadOnlyViews) {
    const withoutCheckpoint = replay([{ method: "sarga/runtime/inspect",
        input: { run, topics: ["boundary", "process", "source"] }, result: { mode: "live", sequence: 5 } }]);
    await assert.rejects(new VsCodeRuntimeInspection(withoutCheckpoint, views).show(run, target, true), /checkpoint revision/u);
    withoutCheckpoint.verify();

    const noOptions = replay([{ method: "sarga/runtime/inspect",
        input: { run, topics: ["boundary", "process", "source"] },
        result: { mode: "live", sequence: 5, revision: "course-observation-5", captureKinds: [] } }]);
    const inspection = new VsCodeRuntimeInspection(noOptions, views);
    await assert.rejects(inspection.show(undefined, target, true), /managed SDK run/u);
    await assert.rejects(inspection.show(run, target, true), /no captures/u);
    noOptions.verify();
}

async function assertActiveEvidence(text: string) {
    const document = vscode.window.activeTextEditor?.document;
    assert.equal(document?.uri.scheme, "sarga-evidence");
    assert.equal(document?.getText(), text);
    await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
}

function replay(replies: readonly Reply[]) {
    // Replace only the SDK reply boundary. The installed macOS SDK cannot boot a project on the Xvfb runner.
    let consumed = 0;
    return {
        async read<T>(method: string, input: unknown): Promise<T> {
            const reply = replies[consumed++];
            assert.ok(reply, `Unexpected SDK request: ${method}`);
            assert.equal(method, reply.method);
            assert.deepEqual(input, reply.input);
            return reply.result as T;
        },
        async run(): Promise<never> {
            assert.fail("This adapter scenario must not start a project run or capture.");
        },
        verify(): void {
            assert.equal(consumed, replies.length);
        },
    };
}
