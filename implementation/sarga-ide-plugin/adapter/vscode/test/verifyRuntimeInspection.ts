import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import type { ArtefactView } from "../src/CreativeProtocol";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import type { ArtefactRef, RunRef, RuntimeObservation, TargetRef } from "../src/SargaProtocol";
import { VsCodeRuntimeInspection } from "../src/VsCodeRuntimeInspection";
import { chooseQuickPickItem } from "./WorkbenchSelection";
import { assertWebview } from "./local/EditorWebviews";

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
        await verifySavedCapture(run, build, portFile, views);
        await verifyLiveCheckpoint(run, portFile, views);
        await verifyUnavailableCapture(run, views);
    } finally {
        views.dispose();
    }
}

async function verifySavedCapture(run: RunRef, build: ArtefactRef, portFile: string, views: ReadOnlyViews) {
    const trace: ArtefactRef = { ...build, format: "sarga-runtime-trace", receiptId: "course-trace" };
    const foreign = { ...trace, target: { ...build.target!, target: "another-game" }, receiptId: "foreign-trace" };
    const representation = "Course runtime trace · game · checkpoint 5";
    const opened: ArtefactView = {
        ref: trace, metadata: {}, entries: [], diagnostics: [], reconstructed: false,
        sources: [], dependencyReceiptIds: [build.receiptId!], representation,
    };
    const sdk = replay([{ method: "sarga/artefacts/open", input: trace, result: opened }]);
    await new VsCodeRuntimeInspection(sdk, views).showResults(run, {
        outputs: [trace, foreign], logs: [], liveLogs: [], sharedLogs: false,
    });
    await clickArchivedRunResult(portFile, trace);
    await assertActiveEvidence(representation);
    sdk.verify();
}

async function verifyLiveCheckpoint(run: RunRef, portFile: string, views: ReadOnlyViews) {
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
    const task = new VsCodeRuntimeInspection(sdk, views).showContext(run);
    await chooseQuickPickItem(portFile, "Inspect an observed SDK entity", "Beacon");
    await task;
    await assertActiveEvidence(JSON.stringify(selected, null, 2));
    sdk.verify();
}

async function verifyUnavailableCapture(run: RunRef, views: ReadOnlyViews) {
    const withoutCheckpoint = replay([{ method: "sarga/runtime/inspect",
        input: { run, topics: ["boundary", "process", "source"] }, result: { mode: "live", sequence: 5 } }]);
    await assert.rejects(new VsCodeRuntimeInspection(withoutCheckpoint, views).captureContext(run), /checkpoint revision/u);
    withoutCheckpoint.verify();

    const noOptions = replay([{ method: "sarga/runtime/inspect",
        input: { run, topics: ["boundary", "process", "source"] },
        result: { mode: "live", sequence: 5, revision: "course-observation-5", captureKinds: [] } }]);
    const inspection = new VsCodeRuntimeInspection(noOptions, views);
    await assert.rejects(inspection.captureContext({ ...run, sdkReview: undefined }), /managed SDK run/u);
    await assert.rejects(inspection.captureContext(run), /no captures/u);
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


export async function clickArchivedRunResult(portFile: string, ref: ArtefactRef): Promise<void> {
    await assertWebview(portFile, "Sarga Run", `(() => {
        const button = [...document.querySelectorAll('button[data-action^="result:"]')]
            .find(item => item.title === ${JSON.stringify(ref.uri)});
        if (!button) return false;
        button.click();
        return true;
    })()`);
    await assertWebview(portFile, "Sarga Run", `(() => {
        const button = document.querySelector('button[data-action="result-action:0"]');
        if (!button || button.disabled) return false;
        button.click();
        return true;
    })()`);
}
