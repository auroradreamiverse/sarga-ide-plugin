import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import type { ArtefactView } from "../src/CreativeProtocol";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import { OperationPhase } from "../src/SargaProtocol";
import type { ArtefactRef, RunRef, RuntimeCapture, RuntimeObservation, TargetRef } from "../src/SargaProtocol";
import { VsCodeRuntimeInspection } from "../src/VsCodeRuntimeInspection";
import { sdkReviews, type ReviewReply } from "./SdkReviewFixture";
import { assertInputValidation, chooseDialogButton, chooseQuickPickItem, dismissQuickInput, fillInputBox } from "./WorkbenchSelection";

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
    const savedFrame = receipt("course-frame.png", "sarga-unreal-frame");
    const frameObservation = { ...checkpoint, captureKinds: ["unreal-frame"] };
    const captureQuery = { run: client, topics, observedAt: frameObservation.sequence, captureFrame: undefined };
    const frameView = { ...saved, ref: { ...savedFrame, uri: "https://sdk.invalid/course-frame.png" } };
    const inventory = { method: "sarga/artefacts/list", input: { target, format: undefined, cursor: undefined },
        result: { revision: "captures-1", items: [{ ref: insights, metadata: saved.metadata }] } };
    const traceObservation = { ...checkpoint, captureKinds: ["trace"] };
    const pinnedRun = { ...client, nativeRunId: "course-client-sdk-run", nativeOperationId: "course-client-sdk-operation" };
    const written = { ...receipt("course-match-report", "sarga.run.report"), nativeOperationId: pinnedRun.nativeOperationId };
    const foreign = { ...receipt("course-server-report", written.format), nativeOperationId: "course-server-sdk-operation" };
    const wrongRole = { ...written, receiptId: "course-dedicated-report" };
    const output = { ...saved, ref: written, representation: "Retained client match report" };
    const operationInventory = { method: "sarga/artefacts/list", input: { target, operationId: pinnedRun.nativeOperationId, cursor: undefined },
        result: { revision: "run-results-1", items: [
            { ref: written, metadata: { availability: "current" } },
            { ref: foreign, metadata: { availability: "current" } },
            { ref: wrongRole, metadata: { availability: "current", roleId: "server" } },
        ] } };
    const savedClientTrace = receipt("retained-client-trace", "sarga-runtime-trace");
    const savedServerTrace = receipt("retained-server-trace", "sarga-runtime-trace");
    const captureBinding = {
        runId: pinnedRun.nativeRunId, buildFingerprint: build.identity, roleId: pinnedRun.role, destinationId: pinnedRun.destinationId,
    };
    const captureMetadata = (roleId: string) => ({
        availability: "current",
        runtimeCapture: JSON.stringify({ observation: { ownerGeneration: pinnedRun.sdkReview?.hostGeneration,
            binding: { ...captureBinding, roleId } } }),
    });
    const captureInventory = { ...inventory, result: { revision: "retained-captures", items: [
        { ref: savedClientTrace, metadata: captureMetadata("client") },
        { ref: savedServerTrace, metadata: captureMetadata("server") },
        { ref: { ...savedServerTrace, receiptId: "malformed-capture" }, metadata: { availability: "current", runtimeCapture: "unreadable" } },
        { ref: { ...savedServerTrace, receiptId: "missing-capture-owner" }, metadata: { availability: "current" } },
        { ref: { ...savedServerTrace, receiptId: "obsolete-host-capture" }, metadata: { ...captureMetadata("client"),
            runtimeCapture: JSON.stringify({ observation: { ownerGeneration: "old-generation", binding: captureBinding } }) } },
    ] } };
    const frozen: RuntimeObservation = { ...checkpoint, captureKinds: ["unreal-frame"], gameRecords: [
        { topic: "world", ordinal: 1, values: { loaded: "Course" } },
        { topic: "entity", ordinal: 2, entity: "Beacon", values: { lit: "true" } },
    ] };
    const observationOfBeacon = { ...frozen, gameRecords: frozen.gameRecords?.slice(1) };
    const exactFrame = { ...savedFrame, receiptId: "reviewed-frame-9", identity: "frame-9-digest" };
    const sdk = sdkReviews(target, [
        ...trace(first),
        ...trace(second),
        { method: "sarga/runtime/compare", input: { before: first, after: second }, result: comparison },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: checkpoint },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: checkpoint },
        { method: "sarga/runtime/inspect", input: { run: client, topics, observedAt: checkpoint.sequence, captureFrame: 8 }, result: expired },
        inventory,
        { method: "sarga/artefacts/open", input: insights, result: saved },
        { method: "sarga/runtime/openSavedInsights", input: { selection: insights }, grantAction: "inspection.open-native",
            grantFingerprint: insights.identity, result: "Opened saved Course Insights trace" },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: { mode: "live", sequence: 10, revision: "no-frames" } },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: frameObservation },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: frameObservation },
        { method: "sarga/runtime/capture", input: { query: captureQuery, kind: "unreal-frame", reviewedObservation: frameObservation },
            grantAction: "inspection.capture", result: { run: client, kind: "unreal-frame", artefact: savedFrame } },
        { method: "sarga/artefacts/open", input: savedFrame, result: frameView },
        inventory,
        { method: "sarga/artefacts/open", input: insights, result: { ...saved, representation: "Reviewed Course trace contents" } },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: traceObservation },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: traceObservation },
        { method: "sarga/runtime/capture", input: { query: captureQuery, kind: "trace", reviewedObservation: traceObservation },
            grantAction: "inspection.capture", result: { ...first, artefact: { ...first.artefact, receiptId: undefined } } },
        { ...inventory, result: { revision: "captures-2", items: [{ ref: insights, metadata: { availability: "stale" } }] } },
        { ...inventory, result: { revision: "captures-3", items: [{ ref: savedFrame, metadata: { availability: "current" } }] } },
        { method: "sarga/artefacts/open", input: savedFrame, result: { ...saved, ref: savedFrame } },
        operationInventory,
        captureInventory,
        operationInventory,
        captureInventory,
        { method: "sarga/artefacts/open", input: written, result: output },
        { method: "sarga/artefacts/open", input: savedClientTrace, result: { ...output, ref: savedClientTrace, representation: undefined } },
        { ...operationInventory, result: undefined, failure: new Error("SDK operation inventory unavailable") },
        { ...captureInventory, result: undefined, failure: new Error("Saved capture inventory unavailable") },
        { method: "sarga/runtime/inspect", input: { run: pinnedRun, entity: "Beacon", topics,
            observedAt: frozen.sequence, recordedReceiptId: undefined, world: frozen.world }, result: observationOfBeacon },
        { method: "sarga/runtime/capture", input: { query: { run: pinnedRun, topics, observedAt: frozen.sequence, captureFrame: 9,
            world: frozen.world }, kind: "unreal-frame", reviewedObservation: frozen }, grantAction: "inspection.capture",
            result: { run: pinnedRun, kind: "unreal-frame", artefact: exactFrame } },
        { method: "sarga/artefacts/open", input: exactFrame, result: { ...saved, ref: exactFrame } },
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

        const cancelFirst = inspection.show(undefined, target, false);
        await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Compare recent captures");
        await dismissQuickInput(portFile, "First runtime capture");
        await cancelFirst;
        const cancelSecond = inspection.show(undefined, target, false);
        await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Compare recent captures");
        await chooseQuickPickItem(portFile, "First runtime capture", "client");
        await dismissQuickInput(portFile, "Second runtime capture");
        await cancelSecond;

        const cancelKind = inspection.show(client, target, true);
        await dismissQuickInput(portFile, "Sarga runtime capture");
        await cancelKind;

        const invalid = assert.rejects(inspection.show(client, target, true), /Frame 8 expired at this checkpoint/u);
        await chooseQuickPickItem(portFile, "Sarga runtime capture", "unreal-frame");
        for (const frame of ["-1", "999999999999999999999999"]) {
            await fillInputBox(portFile, "Sarga frame index", frame);
            await assertInputValidation(portFile, "Sarga frame index", "Enter a nonnegative frame index.");
        }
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

        await assert.rejects(inspection.show(client, target, true), /no captures for this checkpoint/u);
        const cancel = inspection.show(client, target, true);
        await dismissQuickInput(portFile, "Sarga frame index");
        await cancel;

        const remote = assert.rejects(inspection.show(client, target, true), /did not return a local capture file/u);
        await fillInputBox(portFile, "Sarga frame index", "");
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseDialogButton(portFile, "Save this SDK runtime capture?", "Approve");
        await remote;

        const details = inspection.show(undefined, target, false);
        await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Saved evidence");
        await chooseQuickPickItem(portFile, "Saved Sarga runtime receipt", "sarga-unreal-insights");
        await chooseQuickPickItem(portFile, "Saved Insights trace", "View receipt");
        await details;
        await assertEvidence("Reviewed Course trace contents");

        const cancelledCapture = inspection.show(client, target, true);
        await chooseDialogButton(portFile, "Save this SDK runtime capture?", "Cancel");
        await cancelledCapture;
        const noReceipt = assert.rejects(inspection.show(client, target, true), /did not return a capture receipt/u);
        await chooseDialogButton(portFile, "Save this SDK runtime capture?", "Approve");
        await noReceipt;
        const staleCaptures = assert.rejects(inspection.show(undefined, target, false), /No saved SDK runtime captures/u);
        await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Saved evidence");
        await staleCaptures;

        const frameUri = vscode.Uri.parse(savedFrame.uri);
        const png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGMQaFgAAAHUATFEKli4AAAAAElFTkSuQmCC";
        await vscode.workspace.fs.writeFile(frameUri, Buffer.from(png, "base64"));
        try {
            const preview = inspection.show(undefined, target, false);
            await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Saved evidence");
            await chooseQuickPickItem(portFile, "Saved Sarga runtime receipt", "sarga-unreal-frame");
            await preview;
            assert.ok(vscode.window.tabGroups.all.some(group => group.tabs.some(tab => tab.label === "course-frame.png")));
            await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
        } finally {
            await vscode.workspace.fs.delete(frameUri);
        }
        const freshInspection = new VsCodeRuntimeInspection(sdk.requests, views);
        const liveLog = vscode.Uri.joinPath(root, "course-client.log").toString();
        const evidence = { operationId: pinnedRun.nativeOperationId, outputs: [], logs: [], liveLogs: [liveLog], sharedLogs: false };
        const results = freshInspection.showResults(pinnedRun, evidence);
        await dismissQuickInput(portFile, "Open retained Sarga run result");
        await results;
        const report = vscode.window.activeTextEditor?.document.getText() ?? "";
        assert.ok(!report.includes("course-server-report") && !report.includes("course-dedicated-report") &&
            !report.includes("retained-server-trace") && !report.includes("malformed-capture") &&
            !report.includes("missing-capture-owner") && !report.includes("obsolete-host-capture"));
        await assertEvidence(liveLog, "course-match-report", "retained-client-trace");
        const reopened = freshInspection.showResults(pinnedRun, evidence);
        await chooseQuickPickItem(portFile, "Open retained Sarga run result", written.format);
        await reopened;
        await assertEvidence("Retained client match report");
        await freshInspection.showResults({ ...pinnedRun, nativeRunId: undefined }, {
            outputs: [], logs: [], liveLogs: [], sharedLogs: true,
        });
        await assertEvidence("without a link to this role", "no retained outputs or logs for this role");

        await assert.rejects(freshInspection.showResults(pinnedRun, undefined), /exact recorded Sarga run and role/u);
        await assert.rejects(freshInspection.showResults({ ...pinnedRun, build: { ...build, target: undefined } }, evidence),
            /exact recorded Sarga run and role/u);
        const traceResult = freshInspection.showResults({ ...pinnedRun, nativeRunId: undefined }, { ...evidence, operationId: "other-operation",
            outputs: [savedClientTrace, { ...written, receiptId: undefined }, { ...foreign, target: { ...target, target: "other" } }] });
        await chooseQuickPickItem(portFile, "Open retained Sarga run result", savedClientTrace.format);
        await traceResult;
        await assertEvidence(savedClientTrace.receiptId!, savedClientTrace.identity);
        const downstream: ArtefactRef[] = [];
        const partial = freshInspection.showResults(pinnedRun, { ...evidence, outputs: [written],
            logs: [{ ...written, uri: liveLog }], phase: OperationPhase.Failed }, async ref => { downstream.push(ref); });
        await chooseQuickPickItem(portFile, "Open retained Sarga run result", written.format);
        await partial;
        assert.deepEqual(downstream, [written]);
        const partialText = vscode.window.activeTextEditor?.document.getText() ?? "";
        assert.equal(partialText.split(liveLog).length - 1, 1);
        await assertEvidence("SDK operation inventory unavailable", "Saved capture inventory unavailable", written.receiptId!);

        const observed = freshInspection.showContext(pinnedRun, frozen);
        await chooseQuickPickItem(portFile, "Inspect an observed SDK entity", "Beacon");
        await observed;
        await assertEvidence('"entity": "Beacon"');
        await assert.rejects(freshInspection.captureContext({ ...pinnedRun, sdkReview: undefined }, frozen), /managed SDK run/u);
        await assert.rejects(freshInspection.captureContext(pinnedRun, expired, expired.captureOptions?.[0]), /Frame 8 expired/u);
        await assert.rejects(freshInspection.captureContext(pinnedRun, expired, {
            id: "unreal-frame", state: "unavailable", prerequisites: [],
        }), /cannot perform the selected capture/u);
        await vscode.workspace.fs.writeFile(frameUri, Buffer.from(png, "base64"));
        try {
            const frame = freshInspection.captureContext(pinnedRun, frozen, { id: "unreal-frame", state: "supported", prerequisites: [], frame: 9 });
            await chooseDialogButton(portFile, "Save this SDK runtime capture?", "Approve");
            await frame;
            assert.ok(vscode.window.tabGroups.all.some(group => group.tabs.some(tab => tab.label === "course-frame.png")));
            await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
        } finally { await vscode.workspace.fs.delete(frameUri); }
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
