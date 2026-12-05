import * as vscode from "vscode";
import type { ArtefactRef, NativeTestChoice, RunDestination, TargetRef, TestCaseRef } from "../src/SargaProtocol";
import { OperationPhase } from "../src/SargaProtocol";
import { VsCodeTesting } from "../src/VsCodeTesting";
import { sdkReviews } from "./SdkReviewFixture";
import { assertTestExplorerItem, chooseDialogButton, chooseQuickPickItem, dismissQuickInput } from "./WorkbenchSelection";

export async function verifyTestAdmission(root: vscode.Uri, portFile: string): Promise<void> {
    const target: TargetRef = {
        workspace: { id: "course-assertions", root: root.toString(), revision: 1 },
        module: ":course", target: "test", sdk: "sarga", graphFingerprint: "course-tests", dialect: "KOTLIN",
    };
    const build: ArtefactRef = {
        target, uri: vscode.Uri.joinPath(root, "physics-tests.jar").toString(),
        identity: "course-test-graph-1", receiptId: "course-physics-build", format: "jvm-class-archive",
    };
    const scene: ArtefactRef = { ...build, uri: vscode.Uri.joinPath(root, "course-editor.json").toString(),
        receiptId: "course-editor-build", format: "sarga.artifact.uri" };
    const matrix: ArtefactRef = { ...scene, receiptId: "course-test-matrix", format: "sarga-test-matrix" };
    const destination: RunDestination = {
        id: "local-desktop", kind: "local-desktop", platform: "linux", version: "21", architecture: "x64",
        capabilities: { available: [], unavailable: {}, revision: "desktop-jvm-21" },
        launchFormats: ["jvm-class-archive"], readiness: [], acceptsArguments: true, prerequisites: [],
    };
    const choice: NativeTestChoice = {
        choiceId: "course-physics-local", toolchainId: "local-jvm", toolchainRevision: "desktop-jvm-21",
        roleIds: ["main"], destinationId: destination.id, destinationKind: destination.kind,
        evidenceMode: "sarga-assertions", platform: "linux", abi: "x64", availability: "supported", prerequisites: [],
    };
    const declared: TestCaseRef = { id: "beacon-collision", suite: "physics", target, roles: ["main"], native: {
        source: vscode.Uri.joinPath(root, "Collision.sarga").toString(), modes: ["sarga-assertions"],
        cellChoices: [choice], destinationIds: [destination.id], destinations: [destination],
    } };
    const nativeDiscovered = { ...declared, id: "beacon-runtime-collision", suite: "native physics" };
    const native = declared.native!;
    const unavailable = { ...declared, native: { ...native, cellChoices: [{ ...choice, availability: "missingPrerequisites",
        prerequisites: [{ severity: "error", code: "TEST_ENGINE_REQUIRED", message: "Verify the engine profile before running." }],
    }] } };
    const omittedDestination = { ...declared, native: { ...native, destinations: [] } };
    const stale = { ref: { ...build, receiptId: "old-physics-build" }, metadata: { availability: "stale" } };
    const current = { ref: build, metadata: { availability: "current" } };
    const catalogue = { method: "sarga/artefacts/list", input: { target, format: "jvm-class-archive", cursor: undefined },
        result: { revision: "qualified-builds", items: [stale, current] } };
    const discoverBuild = { method: "sarga/tests/discoverBuild", input: { target, build } };
    const projectSource = { method: "sarga/artefacts/list", input: { target, format: undefined, cursor: undefined },
        result: { revision: "test-build-inventory", items: [{ ref: scene, metadata: { availability: "current" } }] } };
    const matrices = { method: "sarga/artefacts/list", input: { target, format: "sarga-test-matrix", cursor: undefined },
        result: { revision: "course-matrices", items: [{ ref: matrix, metadata: { availability: "current" } }] } };
    const submission = {
        method: "sarga/tests/run",
        input: { cases: [declared], build, destinations: [destination], mode: choice.evidenceMode,
            roleIds: choice.roleIds, choiceIds: [choice.choiceId] },
        grantAction: "testing.run",
    };
    const cell = { test: declared, destination, build, diagnostics: [], evidence: [] };
    const sdk = sdkReviews(target, [
        projectSource,
        projectSource,
        { method: "sarga/tests/discover", input: target, result: [declared] },
        { ...catalogue, result: { revision: "stale-builds", items: [stale] } },
        catalogue, { ...discoverBuild, result: [] },
        catalogue, { ...discoverBuild, result: [unavailable] },
        catalogue, { ...discoverBuild, result: [omittedDestination] },
        catalogue,
        catalogue, { ...discoverBuild, result: [declared] },
        catalogue, { ...discoverBuild, result: [declared] },
        catalogue, { ...discoverBuild, result: [declared] },
        { ...submission, result: { id: "course-aborted-test", diagnostics: [], cases: [{ ...cell, status: "unexecuted",
            taskPhase: OperationPhase.Failed }] } },
        catalogue, { ...discoverBuild, result: [declared] },
        { ...submission, result: undefined, failure: new vscode.CancellationError() },
        catalogue, { ...discoverBuild, result: [declared] },
        { ...submission, result: { id: "course-cancelled-test", diagnostics: [], cases: [{ ...cell, status: "cancelled" }] } },
        projectSource,
        { method: "sarga/tests/discoverBuild", input: { target, build: scene }, result: [nativeDiscovered] },
        { ...matrices, result: { revision: "old-matrices", items: [{ ref: matrix, metadata: { availability: "stale" } }] } },
        matrices,
        { method: "sarga/tests/retained", input: matrix, result: [
            { test: { ...declared, id: "course-gravity" }, destination, status: "failed", build, diagnostics: [], evidence: [] },
        ] },
        matrices,
    ]);
    const output = vscode.window.createOutputChannel("Sarga Test Explorer admission fixture", { log: true });
    const testing = new VsCodeTesting({ activeTarget: async () => target }, sdk.requests, output);
    try {
        const cancelDiscovery = vscode.commands.executeCommand("sarga.discoverTests", root);
        await dismissQuickInput(portFile, "Sarga test discovery source");
        await cancelDiscovery;
        const discover = vscode.commands.executeCommand("sarga.discoverTests", root);
        await chooseQuickPickItem(portFile, "Sarga test discovery source", "Project tests");
        await discover;
        await vscode.commands.executeCommand("workbench.view.extension.test");
        await assertTestExplorerItem(portFile, declared.id);

        await vscode.commands.executeCommand("testing.runAll");
        await assertTestExplorerItem(portFile, declared.id, "error");
        for (const needsCell of [false, false, true]) {
            const run = vscode.commands.executeCommand("testing.runAll");
            await chooseQuickPickItem(portFile, "Sarga test build", "course-physics-build");
            if (needsCell) await chooseQuickPickItem(portFile, "Review Sarga test cell", "local-jvm · sarga-assertions");
            await run;
            await assertTestExplorerItem(portFile, declared.id, "error");
        }
        const cancelBuild = vscode.commands.executeCommand("testing.runAll");
        await dismissQuickInput(portFile, "Sarga test build");
        await cancelBuild;
        await assertTestExplorerItem(portFile, declared.id, "skipped");
        const cancelCell = vscode.commands.executeCommand("testing.runAll");
        await chooseQuickPickItem(portFile, "Sarga test build", "course-physics-build");
        await dismissQuickInput(portFile, "Review Sarga test cell");
        await cancelCell;
        await assertTestExplorerItem(portFile, declared.id, "skipped");

        const refused = vscode.commands.executeCommand("testing.runAll");
        await chooseQuickPickItem(portFile, "Sarga test build", "course-physics-build");
        await chooseQuickPickItem(portFile, "Review Sarga test cell", "local-jvm · sarga-assertions");
        await chooseDialogButton(portFile, "Run the selected Sarga test cell?", "Cancel");
        await refused;
        await assertTestExplorerItem(portFile, declared.id, "skipped");

        for (const state of ["error", "skipped", "skipped"] as const) {
            const run = vscode.commands.executeCommand("testing.runAll");
            await chooseQuickPickItem(portFile, "Sarga test build", "course-physics-build");
            await chooseQuickPickItem(portFile, "Review Sarga test cell", "local-jvm · sarga-assertions");
            await chooseDialogButton(portFile, "Run the selected Sarga test cell?", "Approve");
            await run;
            await assertTestExplorerItem(portFile, declared.id, state);
        }

        const nativeDiscovery = vscode.commands.executeCommand("sarga.discoverTests", root);
        await chooseQuickPickItem(portFile, "Sarga test discovery source", scene.format);
        await nativeDiscovery;
        const skipped = new vscode.CancellationTokenSource();
        try {
            skipped.cancel();
            await testing.retryProfile.runHandler(new vscode.TestRunRequest(undefined, undefined, testing.retryProfile), skipped.token);
        } finally {
            skipped.dispose();
        }
        const retry = new vscode.CancellationTokenSource();
        const request = new vscode.TestRunRequest(undefined, undefined, testing.retryProfile);
        try {
            await testing.retryProfile.runHandler(request, retry.token);
            await assertTestExplorerItem(portFile, nativeDiscovered.id, "error");
            const wrongCase = testing.retryProfile.runHandler(request, retry.token);
            await chooseQuickPickItem(portFile, "Saved Sarga test matrix", "course-test-matrix");
            await wrongCase;
            await assertTestExplorerItem(portFile, nativeDiscovered.id, "error");
            const cancelMatrix = testing.retryProfile.runHandler(request, retry.token);
            await dismissQuickInput(portFile, "Saved Sarga test matrix");
            await cancelMatrix;
            await assertTestExplorerItem(portFile, nativeDiscovered.id);
        } finally {
            retry.dispose();
        }
        sdk.verify();
    } finally {
        testing.dispose();
        output.dispose();
    }
}
