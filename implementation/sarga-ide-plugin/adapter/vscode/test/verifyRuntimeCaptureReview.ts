import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import type { ArtefactView } from "../src/CreativeProtocol";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import { OperationPhase } from "../src/SargaProtocol";
import type { ArtefactRef, RunRef, RuntimeCapture, RuntimeObservation, TargetRef } from "../src/SargaProtocol";
import { VsCodeRuntimeInspection } from "../src/VsCodeRuntimeInspection";
import { sdkReviews, type ReviewReply } from "./SdkReviewFixture";
import { assertInputValidation, chooseDialogButton, chooseQuickPickItem, dismissQuickInput, fillInputBox } from "./WorkbenchSelection";
import { until } from "./local/EditorPrompts";
import { assertWebview, webviewTabs } from "./local/EditorWebviews";
import { clickArchivedRunResult } from "./verifyRuntimeInspection";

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
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: checkpoint },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: checkpoint },
        { method: "sarga/runtime/inspect", input: { run: client, topics, observedAt: checkpoint.sequence, captureFrame: 8 }, result: expired },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: { mode: "live", sequence: 10, revision: "no-frames" } },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: frameObservation },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: frameObservation },
        { method: "sarga/runtime/capture", input: { query: captureQuery, kind: "unreal-frame", reviewedObservation: frameObservation },
            grantAction: "inspection.capture", result: { run: client, kind: "unreal-frame", artefact: savedFrame } },
        { method: "sarga/artefacts/open", input: savedFrame, result: frameView },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: traceObservation },
        { method: "sarga/runtime/inspect", input: { run: client, topics }, result: traceObservation },
        { method: "sarga/runtime/capture", input: { query: captureQuery, kind: "trace", reviewedObservation: traceObservation },
            grantAction: "inspection.capture", result: { ...first, artefact: { ...first.artefact, receiptId: undefined } } },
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
            const command = inspection.captureContext(capture.run);
            await chooseDialogButton(portFile, "Save this SDK runtime capture?", "Approve");
            await command;
            await assertEvidence(`"sequence": ${capture.observationSequence}`);
        }

        const cancelKind = inspection.captureContext(client);
        await dismissQuickInput(portFile, "Sarga runtime capture");
        await cancelKind;

        const invalid = assert.rejects(inspection.captureContext(client), /Frame 8 expired at this checkpoint/u);
        await chooseQuickPickItem(portFile, "Sarga runtime capture", "unreal-frame");
        for (const frame of ["-1", "999999999999999999999999"]) {
            await fillInputBox(portFile, "Sarga frame index", frame);
            await assertInputValidation(portFile, "Sarga frame index", "Enter a nonnegative frame index.");
        }
        await fillInputBox(portFile, "Sarga frame index", "8");
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await invalid;

        await assert.rejects(inspection.captureContext(client), /no captures for this checkpoint/u);
        const cancel = inspection.captureContext(client);
        await dismissQuickInput(portFile, "Sarga frame index");
        await cancel;

        const remote = assert.rejects(inspection.captureContext(client), /did not return a local capture file/u);
        await fillInputBox(portFile, "Sarga frame index", "");
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseDialogButton(portFile, "Save this SDK runtime capture?", "Approve");
        await remote;

        const cancelledCapture = inspection.captureContext(client);
        await chooseDialogButton(portFile, "Save this SDK runtime capture?", "Cancel");
        await cancelledCapture;
        const noReceipt = assert.rejects(inspection.captureContext(client), /did not return a capture receipt/u);
        await chooseDialogButton(portFile, "Save this SDK runtime capture?", "Approve");
        await noReceipt;
        const frameUri = vscode.Uri.parse(savedFrame.uri);
        const png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGMQaFgAAAHUATFEKli4AAAAAElFTkSuQmCC";
        const freshInspection = new VsCodeRuntimeInspection(sdk.requests, views);
        const liveLog = vscode.Uri.joinPath(root, "course-client.log").toString();
        const evidence = { operationId: pinnedRun.nativeOperationId, outputs: [], logs: [], liveLogs: [liveLog], sharedLogs: false };
        await freshInspection.showResults(pinnedRun, evidence);
        const archived = webviewTabs().filter(panel => panel.label === "Sarga Run").at(-1);
        const report = String(archived?.evaluate("document.body.textContent"));
        assert.ok(!report.includes("course-server-report") && !report.includes("course-dedicated-report") &&
            !report.includes("retained-server-trace") && !report.includes("malformed-capture") &&
            !report.includes("missing-capture-owner") && !report.includes("obsolete-host-capture"));
        assert.ok([liveLog, "course-match-report", "retained-client-trace"].every(text => report.includes(text)));
        await clickArchivedRunResult(portFile, written);
        await assertEvidence("Retained client match report");
        await freshInspection.showResults({ ...pinnedRun, nativeRunId: undefined }, {
            outputs: [], logs: [], liveLogs: [], sharedLogs: true,
        });
        await assertWebview(portFile, "Sarga Run",
            'document.body.textContent.includes("without a link to this role") && ' +
            'document.body.textContent.includes("No artefacts for this run")');

        await assert.rejects(freshInspection.showResults(pinnedRun, undefined), /exact recorded Sarga run and role/u);
        await assert.rejects(freshInspection.showResults({ ...pinnedRun, build: { ...build, target: undefined } }, evidence),
            /exact recorded Sarga run and role/u);
        await freshInspection.showResults({ ...pinnedRun, nativeRunId: undefined }, { ...evidence, operationId: "other-operation",
            outputs: [savedClientTrace, { ...written, receiptId: undefined }, { ...foreign, target: { ...target, target: "other" } }] });
        await clickArchivedRunResult(portFile, savedClientTrace);
        await assertEvidence(savedClientTrace.receiptId!, savedClientTrace.identity);
        const downstream: ArtefactRef[] = [];
        await freshInspection.showResults(pinnedRun, { ...evidence, outputs: [written],
            logs: [{ ...written, uri: liveLog }], phase: OperationPhase.Failed }, async ref => { downstream.push(ref); });
        await clickArchivedRunResult(portFile, written);
        await until(() => downstream.length === 1 ? true : undefined, "the archived result opens");
        assert.deepEqual(downstream, [written]);
        const pane = webviewTabs().filter(panel => panel.label === "Sarga Run").at(-1);
        const partialText = String(pane?.evaluate("document.body.textContent"));
        assert.equal(partialText.split(liveLog).length - 1, 1);
        assert.ok(["SDK operation inventory unavailable", "Saved capture inventory unavailable", written.receiptId!]
            .every(text => partialText.includes(text)));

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
    await until(() => {
        const document = vscode.window.activeTextEditor?.document;
        return document?.uri.scheme === "sarga-evidence" && parts.every(part => document.getText().includes(part))
            ? true : undefined;
    }, `visible evidence: ${parts.join(", ")}`);
    await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
}
