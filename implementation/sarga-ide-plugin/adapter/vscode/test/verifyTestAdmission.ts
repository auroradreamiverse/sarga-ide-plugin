import * as vscode from "vscode";
import type { ArtefactRef, NativeTestChoice, RunDestination, TargetRef, TestCaseRef } from "../src/SargaProtocol";
import { VsCodeTesting } from "../src/VsCodeTesting";
import { sdkReviews } from "./SdkReviewFixture";
import { assertTestExplorerItem, chooseDialogButton, chooseQuickPickItem } from "./WorkbenchSelection";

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
    const sdk = sdkReviews(target, [
        projectSource,
        { method: "sarga/tests/discover", input: target, result: [declared] },
        { ...catalogue, result: { revision: "stale-builds", items: [stale] } },
        catalogue, { ...discoverBuild, result: [] },
        catalogue, { ...discoverBuild, result: [unavailable] },
        catalogue, { ...discoverBuild, result: [omittedDestination] },
        catalogue, { ...discoverBuild, result: [declared] },
        projectSource,
        { method: "sarga/tests/discoverBuild", input: { target, build: scene }, result: [declared] },
    ]);
    const output = vscode.window.createOutputChannel("Sarga Test Explorer admission fixture", { log: true });
    const testing = new VsCodeTesting({ activeTarget: async () => target }, sdk.requests, output);
    try {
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

        const refused = vscode.commands.executeCommand("testing.runAll");
        await chooseQuickPickItem(portFile, "Sarga test build", "course-physics-build");
        await chooseQuickPickItem(portFile, "Review Sarga test cell", "local-jvm · sarga-assertions");
        await chooseDialogButton(portFile, "Run the selected Sarga test cell?", "Cancel");
        await refused;
        await assertTestExplorerItem(portFile, declared.id, "skipped");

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
        sdk.verify();
    } finally {
        testing.dispose();
        output.dispose();
    }
}
