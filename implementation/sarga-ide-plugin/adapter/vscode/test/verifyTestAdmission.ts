import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import type { ArtefactRef, NativeTestChoice, RunDestination, TargetRef, TestCaseRef } from "../src/SargaProtocol";
import { OperationPhase } from "../src/SargaProtocol";
import { VsCodeTesting } from "../src/VsCodeTesting";
import type { ContextualActionCandidate } from "../src/ActionContextProtocol";
import { webviewTabs, assertWebview } from "./local/EditorWebviews";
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
    const cellResult = { ...cell, status: "failed", duration: "PT0.5S", evidence: [matrix], native: {
        matrixId: "course-physics-matrix", matrixReceipt: matrix, cellId: "beacon-collision-main", roleId: "main",
        mode: choice.evidenceMode, choice, assertions: [{ id: "collision", passed: false }], logs: [],
    } };
    const otherMatrix = { ...matrix, receiptId: "course-prior-matrix", identity: "prior-graph" };
    const savedMatrices = { ...matrices, result: { revision: "two-matrices", items: [
        { ref: matrix, metadata: { availability: "current" } }, { ref: otherMatrix, metadata: { availability: "current" } },
    ] } };
    const gradleTest: TestCaseRef = { target, id: "lighting-test", suite: "lighting", roles: [], gradleTask: ":course:testLighting" };
    const reported = { ...cell, test: gradleTest, status: "failed", duration: "PT0.2S",
        diagnostics: [{ code: "LIGHTING_ASSERTION", severity: "error", message: "Expected light output 12." }] };
    const gradleSuite = { method: "sarga/tests/discover", input: target, result: [gradleTest] };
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
        { ...discoverBuild, result: [declared, nativeDiscovered] },
        { ...discoverBuild, result: [declared, nativeDiscovered] },
        { ...discoverBuild, result: [declared, nativeDiscovered] },
        { ...submission, result: { id: "course-suite-run", diagnostics: [], cases: [cellResult] } },
        { method: "sarga/tests/retained", input: matrix, result: [cellResult] },
        savedMatrices,
        { method: "sarga/tests/compare", input: { before: matrix, after: otherMatrix, kind: "test" },
            result: { differences: { status: "failed → passed" }, diagnostics: [] } },
        { method: "sarga/tests/rerun", input: { selection: cellResult }, grantAction: "testing.run",
            result: { id: "course-cell-retry", diagnostics: [], cases: [{ ...cellResult, status: "passed" }] } },
        { method: "sarga/tests/retained", input: matrix, result: undefined,
            failure: new Error("TEST_RETRY_SELECTION_CHANGED: The original test build has changed.") },
        savedMatrices,
        { method: "sarga/tests/compare", input: { before: matrix, after: otherMatrix, kind: "test" },
            result: { differences: {}, diagnostics: [] } },
        { ...discoverBuild, result: [nativeDiscovered] },
        matrices,
        projectSource,
        projectSource,
        { ...gradleSuite, result: [] },
        projectSource, gradleSuite,
        projectSource, gradleSuite, gradleSuite,
        { method: "sarga/tests/run", input: { cases: [gradleTest], destinations: [] }, grantAction: "testing.run",
            result: undefined, snapshot: { id: "retained-lighting-test", diagnostics: [], cases: [reported] },
            failure: new Error("SDK test transport stopped after recording the assertion") },
        { method: "sarga/tests/rerun", input: { selection: reported }, grantAction: "testing.run",
            result: { id: "lighting-test-retry", diagnostics: [], cases: [{ ...reported, status: "passed", diagnostics: [] }] } },
    ]);
    const output = vscode.window.createOutputChannel("Sarga Test Explorer admission fixture", { log: true });
    const views = new ReadOnlyViews();
    const testing = new VsCodeTesting({ activeTarget: async () => target }, sdk.requests, output, views);
    try {
        const cancelDiscovery = testing.refreshTarget(target, true);
        await dismissQuickInput(portFile, "Sarga test discovery source");
        await cancelDiscovery;
        const discover = testing.refreshTarget(target, true);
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

        const nativeDiscovery = testing.refreshTarget(target, true);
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
        const handlers = new Map(testing.contextualHandlers());
        const suiteSelection = { test: declared, build: { target, build }, suite: true };
        const suite = { selection: { subject: { workflow: { test: suiteSelection } } }, scope: {},
            action: { id: "test.run-suite", label: "Run Suite", candidates: [] },
            candidate: { label: declared.suite, target, requiresGradlePreparation: false,
                workflow: { test: suiteSelection, artefacts: [], logUris: [] } } };
        const caseSelection = { ...suiteSelection, suite: false };
        const runCase = handlers.get("test.run-case")!({
            ...suite, action: { ...suite.action, id: "test.run-case" },
            selection: { subject: { workflow: { test: caseSelection } } },
            candidate: { ...suite.candidate, workflow: { ...suite.candidate.workflow, test: caseSelection } },
        });
        await chooseQuickPickItem(portFile, "Review Sarga test cell", "local-jvm · sarga-assertions");
        await chooseDialogButton(portFile, "Run the selected Sarga test cell?", "Cancel");
        await runCase;
        const runSuite = handlers.get("test.run-suite")!(suite);
        await chooseQuickPickItem(portFile, "Review Sarga test cell", "local-jvm · sarga-assertions");
        await chooseDialogButton(portFile, "Run the selected Sarga test cell?", "Approve");
        await runSuite;

        const cellActions = { ...suite, candidate: { ...suite.candidate,
            workflow: { testResult: cellResult, artefacts: [matrix], logUris: [] } } };
        const openMatrix = testing.openMatrix(matrix, async selected => {
            assert.deepEqual(selected, cellResult);
            await handlers.get("test.results")!(cellActions);
        });
        await chooseQuickPickItem(portFile, "Sarga test matrix cells", declared.id);
        await openMatrix;
        assert.ok(vscode.window.activeTextEditor?.document.getText().includes("PT0.5S"));
        assert.ok(vscode.window.activeTextEditor?.document.getText().includes("Failed · collision"));
        const compare = handlers.get("test.compare")!(cellActions);
        await chooseQuickPickItem(portFile, "Compare Sarga test results with", "course-prior-matrix");
        await compare;
        assert.ok(vscode.window.activeTextEditor?.document.getText().includes("status · failed → passed"));
        const refusedRetry = handlers.get("test.retry")!(cellActions);
        await chooseDialogButton(portFile, "Retry the selected Sarga test cell?", "Cancel");
        await refusedRetry;
        const approvedRetry = handlers.get("test.retry")!(cellActions);
        await chooseDialogButton(portFile, "Retry the selected Sarga test cell?", "Approve");
        await approvedRetry;
        const historical = testing.openMatrix(matrix, async () => assert.fail("A changed retry selection must not offer a cell action."));
        await chooseQuickPickItem(portFile, "Sarga test matrix cells", "Compare Saved Matrices");
        assert.ok(vscode.window.activeTextEditor?.document.getText().includes("TEST_RETRY_SELECTION_CHANGED"));
        await chooseQuickPickItem(portFile, "Compare Sarga test results with", "course-prior-matrix");
        await historical;

        const invoke = async (id: string, candidate?: ContextualActionCandidate) => handlers.get(id)!({
            selection: { subject: { target } }, scope: {}, action: { id, label: id, candidates: [] }, candidate,
        });
        await assert.rejects(invoke("test.run"), /exact Sarga test target/u);
        await assert.rejects(invoke("test.run-case", suite.candidate), /exact Sarga test case or suite/u);
        await assert.rejects(invoke("test.results"), /exact retained Sarga test cell/u);
        await assert.rejects(invoke("test.run-suite", suite.candidate), /suite changed/u);
        await assert.rejects(invoke("test.compare", { ...cellActions.candidate, workflow: {
            ...cellActions.candidate.workflow, testResult: { ...cellResult, native: undefined, evidence: [] },
        } }), /no saved test result to compare/u);
        await assert.rejects(invoke("test.compare", cellActions.candidate), /No other saved Sarga test result/u);
        const targetChoice = { target, label: "Course tests", requiresGradlePreparation: false };
        const cancelSource = invoke("test.run", targetChoice);
        await dismissQuickInput(portFile, "Sarga test discovery source");
        await cancelSource;
        const noTests = invoke("test.run", targetChoice);
        await chooseQuickPickItem(portFile, "Sarga test discovery source", "Project tests");
        await noTests;
        assert.ok(vscode.window.activeTextEditor?.document.getText().includes("No tests in this scope."));
        const cancelSuite = invoke("test.run", targetChoice);
        await chooseQuickPickItem(portFile, "Sarga test discovery source", "Project tests");
        await cancelSuite;
        const closed = [...webviewTabs()].reverse().find(panel => panel.label === "Sarga Run");
        assert.ok(closed);
        closed.dispose();
        const preserved = invoke("test.run", targetChoice);
        await chooseQuickPickItem(portFile, "Sarga test discovery source", "Project tests");
        await preserved;
        const runPanel = [...webviewTabs()].reverse().find(panel => panel.label === "Sarga Run");
        assert.ok(runPanel);
        assert.equal(runPanel.evaluate('document.querySelector("[data-action=run]").disabled'), true);
        runPanel.evaluate('document.querySelector("[data-action^=suite]").click()');
        assert.equal(runPanel.evaluate('document.querySelector("[role=checkbox]").getAttribute("aria-checked")'), "true");
        runPanel.evaluate('document.querySelector("[data-action=run]").click()');
        await chooseDialogButton(portFile, "Run the selected Sarga test?", "Approve");
        await assertTestExplorerItem(portFile, gradleTest.id, "failed");
        await assertWebview(portFile, "Sarga Run", '!document.querySelector("[data-action=run]").disabled');
        assert.match(String(runPanel.evaluate('document.querySelector("article").textContent')),
            /lighting-test[\s\S]*failed[\s\S]*Expected light output 12/u);
        runPanel.evaluate('document.querySelector("[data-action^=retry]").click()');
        await chooseDialogButton(portFile, "Retry the selected Sarga test cell?", "Approve");
        await assertWebview(portFile, "Sarga Run",
            '[...document.querySelectorAll("article")].some(row => row.textContent.includes("passed"))');
        assert.equal(runPanel.evaluate('document.querySelectorAll("article").length'), 2);
        await invoke("test.results", { ...targetChoice, workflow: { testResult: reported, artefacts: [], logUris: [] } });
        assert.ok(vscode.window.activeTextEditor?.document.getText().includes("Expected light output 12."));
        sdk.verify();
    } finally {
        testing.dispose();
        views.dispose();
        output.dispose();
    }
}
