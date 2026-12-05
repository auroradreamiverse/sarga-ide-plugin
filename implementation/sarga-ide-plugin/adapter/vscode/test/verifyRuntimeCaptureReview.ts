import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import type { ArtefactView } from "../src/CreativeProtocol";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import type { ArtefactRef, RunRef, RuntimeCapture, RuntimeObservation, TargetRef } from "../src/SargaProtocol";
import { VsCodeRuntimeInspection } from "../src/VsCodeRuntimeInspection";
import { sdkReviews, type ReviewReply } from "./SdkReviewFixture";
import { chooseDialogButton, chooseQuickPickItem, fillInputBox } from "./WorkbenchSelection";

const topics = ["boundary", "process", "source"];

export async function verifyRuntimeCaptureReview(root: vscode.Uri, portFile: string) {
    const target: TargetRef = {
        workspace: { id: "capture", root: root.toString(), revision: 1 },
        module: ":", target: "course", sdk: "sarga", graphFingerprint: "course-runtime-graph", dialect: "KOTLIN",
    };
    const receipt = (id: string, format: string): ArtefactRef => ({
        target, uri: vscode.Uri.joinPath(root, id).toString(), identity: `${id}-digest`, receiptId: id, format,
    });
    const build = receipt("course-build", "sarga.unreal.package");
    const client: RunRef = {
        id: "client-run", build, role: "client", destinationId: "desktop-packaged", processId: "1201",
        nativeBinding: { buildFingerprint: build.identity, roleId: "client", destinationId: "desktop-packaged" },
        sdkReview: { hostSession: "course-owner", hostGeneration: "generation-1", sdkRevision: "sdk-0b23a91bea0d",
            graphRevision: target.graphFingerprint, planId: "course-plan", planRevision: "course-plan-1", buildFingerprint: build.identity },
    };
    const server: RunRef = { ...client, id: "server-run", role: "server", processId: "1202", nativeBinding: undefined };
    const first = { run: client, kind: "trace", artefact: receipt("before-trace", "sarga-runtime-trace"), observationSequence: 4 };
    const second = { run: server, kind: "trace", artefact: receipt("after-trace", "sarga-runtime-trace"), observationSequence: 6 };
    const checkpoint: RuntimeObservation = {
        mode: "live", sequence: 7, revision: "frame-options-1", world: "/Game/Course", captureKinds: ["trace", "unreal-frame"],
    };
    const expired: RuntimeObservation = { ...checkpoint, captureKinds: ["trace"],
        captureOptions: [{ id: "unreal-frame", state: "unavailable", frame: 8,
            prerequisites: [{ severity: "error", code: "FRAME_EXPIRED", message: "Frame 8 expired at this checkpoint." }] }] };
    const insights = receipt("course.utrace", "sarga-unreal-insights");
    const saved: ArtefactView = {
        ref: insights, metadata: { availability: "current" }, entries: [], diagnostics: [], sources: [],
        dependencyReceiptIds: [build.receiptId!], reconstructed: false,
    };
    const comparison = { before: first.artefact.receiptId, after: second.artefact.receiptId, changed: ["process"] };
    const sdk = sdkReviews(target, [
        ...trace(first),
        ...trace(second),
        { method: "sarga/runtime/compare", input: { before: first, after: second }, result: comparison },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: checkpoint },
        { method: "sarga/runtime/inspect", input: { run: client, topics, observedAt: checkpoint.sequence, captureFrame: 8 }, result: expired },
        { method: "sarga/artefacts/list", input: { target, format: undefined, cursor: undefined },
            result: { revision: "captures-1", items: [{ ref: insights, metadata: saved.metadata }] } },
        { method: "sarga/artefacts/open", input: insights, result: saved },
        { method: "sarga/runtime/openSavedInsights", input: { selection: insights }, grantAction: "inspection.open-native",
            grantFingerprint: insights.identity, result: "Opened saved Course Insights trace" },
    ]);
    const views = new ReadOnlyViews();
    const inspection = new VsCodeRuntimeInspection(sdk.requests, views);
    try {
        for (const capture of [first, second]) {
            const command = inspection.show(capture.run, target, true);
            await chooseDialogButton(portFile, "Save this SDK runtime capture?", "Approve");
            await command;
            await assertEvidence(`"sequence": ${capture.observationSequence}`);
        }

        const compare = inspection.show(undefined, target, false);
        await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Compare recent captures");
        await chooseQuickPickItem(portFile, "First runtime capture", "client");
        await chooseQuickPickItem(portFile, "Second runtime capture", "trace");
        await compare;
        await assertEvidence('"before": "before-trace"', '"after": "after-trace"');

        const invalid = assert.rejects(inspection.show(client, target, true), /Frame 8 expired at this checkpoint/u);
        await chooseQuickPickItem(portFile, "Sarga runtime capture", "unreal-frame");
        await fillInputBox(portFile, "Sarga frame index", "8");
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await invalid;

        const open = inspection.show(undefined, target, false);
        await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Saved evidence");
        await chooseQuickPickItem(portFile, "Saved Sarga runtime receipt", "sarga-unreal-insights");
        await chooseQuickPickItem(portFile, "Saved Insights trace", "Open in Unreal Insights");
        await chooseDialogButton(portFile, "Open the saved trace in Unreal Insights?", "Approve");
        await open;
        await assertEvidence("Opened saved Course Insights trace");
        sdk.verify();
    } finally {
        views.dispose();
    }
}

function trace(capture: RuntimeCapture): ReviewReply[] {
    const observation: RuntimeObservation = { mode: "live", sequence: capture.observationSequence!,
        revision: `${capture.run.id}-observation`, profile: "desktop", captureKinds: ["trace"] };
    const { run } = capture;
    return [
        { method: "sarga/runtime/inspect", input: { run, topics }, result: observation },
        { method: "sarga/runtime/capture", input: { query: { run, topics, observedAt: observation.sequence, captureFrame: undefined },
            kind: "trace", reviewedObservation: observation }, grantAction: "inspection.capture", result: capture },
        { method: "sarga/runtime/inspect", input: { run, topics, recordedReceiptId: capture.artefact.receiptId },
            result: { ...observation, mode: "recorded", gameRecords: [] } },
    ];
}

async function assertEvidence(...parts: string[]) {
    const document = vscode.window.activeTextEditor?.document;
    assert.equal(document?.uri.scheme, "sarga-evidence");
    for (const part of parts) assert.ok(document?.getText().includes(part), `Missing visible evidence: ${part}`);
    await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
}
