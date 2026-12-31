import { until } from "./local/EditorPrompts";
import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import type { ArtefactRef, NativeTestChoice, RunDestination, TargetRef, TestCaseRef } from "../src/SargaProtocol";
import { VsCodeTesting } from "../src/VsCodeTesting";
import type { ContextualActionCandidate } from "../src/ActionContextProtocol";
import { webviewTabs, assertWebview } from "./local/EditorWebviews";
import { sdkReviews } from "./SdkReviewFixture";
import { chooseDialogButton, chooseQuickPickItem } from "./WorkbenchSelection";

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
    const cell = { test: declared, destination, build, diagnostics: [], evidence: [] };
    const cellResult = { ...cell, status: "failed", duration: "PT0.5S", evidence: [matrix], native: {
        matrixId: "course-physics-matrix", matrixReceipt: matrix, cellId: "beacon-collision-main", roleId: "main",
        mode: choice.evidenceMode, choice, assertions: [{ id: "collision", passed: false }], logs: [],
    } };
    const otherMatrix = { ...matrix, receiptId: "course-prior-matrix", identity: "prior-graph" };
    const gradleTest: TestCaseRef = { target, id: "lighting-test", suite: "lighting", roles: [], gradleTask: ":course:testLighting" };
    const reported = { ...cell, test: gradleTest, status: "failed", duration: "PT0.2S",
        diagnostics: [{ code: "LIGHTING_ASSERTION", severity: "error", message: "Expected light output 12." }] };
    const buildListing = { method: "sarga/artefacts/list", input: { target, cursor: undefined, format: undefined },
        result: { revision: "saved-1", items: [] } };
    const gradleSuite = { method: "sarga/tests/discover", input: target, result: [gradleTest] };
    const nativeSuite = { method: "sarga/tests/discoverBuild", input: { target, build }, result: [declared] };
    const cells = { method: "sarga/tests/retained", input: matrix, result: [cellResult] };
    const sdk = sdkReviews(target, [
        buildListing, { ...gradleSuite, result: [] },
        buildListing, gradleSuite, gradleSuite,
        { method: "sarga/tests/run", input: { cases: [gradleTest], destinations: [] }, grantAction: "testing.run",
            result: undefined, snapshot: { id: "retained-lighting-test", diagnostics: [], cases: [reported] },
            failure: new Error("SDK test transport stopped after recording the assertion") },
        { method: "sarga/tests/rerun", input: { selection: reported }, grantAction: "testing.run",
            result: { id: "lighting-test-retry", diagnostics: [], cases: [{ ...reported, status: "passed", diagnostics: [] }] } },
        { ...nativeSuite, result: [] }, nativeSuite, nativeSuite, nativeSuite,
        { method: "sarga/tests/run", input: { cases: [declared], build, destinations: [destination],
            mode: choice.evidenceMode, roleIds: choice.roleIds, choiceIds: [choice.choiceId] }, grantAction: "testing.run",
            result: { id: "native-test-1", diagnostics: [], cases: [cellResult] } },
        cells,
        { method: "sarga/artefacts/list", input: { target, cursor: undefined, format: "sarga-test-matrix" },
            result: { revision: "saved-matrices", items: [matrix, otherMatrix].map(ref => ({ ref, metadata: { availability: "current" } })) } },
        { method: "sarga/tests/compare", input: { before: matrix, after: otherMatrix, kind: "test" },
            result: { before: matrix, after: otherMatrix, differences: { status: "failed → passed" }, diagnostics: [] } },
    ]);
    const views = new ReadOnlyViews();
    const testing = new VsCodeTesting(sdk.requests, views);
    const handlers = new Map(testing.contextualHandlers());
    const currentPanel = () => {
        const panel = [...webviewTabs()].reverse().find(item => item.label === "Sarga Run");
        assert.ok(panel);
        return panel;
    };
    const invoke = async (id: string, candidate?: ContextualActionCandidate) => handlers.get(id)!({
        selection: { subject: { target } }, scope: {}, action: { id, label: id, candidates: [] }, candidate,
    });
    try {
        const targetChoice = { target, label: "Course tests", requiresGradlePreparation: false };
        const empty = invoke("test.run", targetChoice);
        await chooseQuickPickItem(portFile, "Sarga test discovery source", "Project tests");
        await empty;
        assert.match(vscode.window.activeTextEditor?.document.getText() ?? "", /No tests in this scope/u);

        const open = invoke("test.run", targetChoice);
        await chooseQuickPickItem(portFile, "Sarga test discovery source", "Project tests");
        await open;
        const runPanel = currentPanel();
        assert.equal(runPanel.evaluate('document.querySelector("[data-action=run]").disabled'), true);
        runPanel.evaluate('document.querySelector("[data-action^=suite]").click()');
        assert.equal(runPanel.evaluate('document.querySelector("[role=checkbox]").getAttribute("aria-checked")'), "true");
        runPanel.evaluate('document.querySelector("[data-action=run]").click()');
        await chooseDialogButton(portFile, "Run the selected Sarga test?", "Approve");
        await assertWebview(portFile, "Sarga Run", '!document.querySelector("[data-action=run]").disabled');
        assert.match(String(runPanel.evaluate('document.querySelector("article").textContent')),
            /lighting-test[\s\S]*failed[\s\S]*Expected light output 12/u);
        runPanel.evaluate('document.querySelector("[data-action^=retry]").click()');
        await chooseDialogButton(portFile, "Retry the selected Sarga test cell?", "Approve");
        await assertWebview(portFile, "Sarga Run",
            '[...document.querySelectorAll("article")].some(row => row.textContent.includes("passed"))');
        assert.equal(runPanel.evaluate('document.querySelectorAll("article").length'), 2);

        const exactCase = { ...targetChoice, workflow: { test: { test: declared, build: { target, build } },
            artefacts: [], logUris: [] } };
        await assert.rejects(invoke("test.run-case", exactCase), /case or suite changed/u);
        await invoke("test.run-case", exactCase);
        const nativePanel = currentPanel();
        nativePanel.evaluate('document.querySelector("[role=checkbox]").click()');
        nativePanel.evaluate('document.querySelector("[data-action=run]").click()');
        await chooseQuickPickItem(portFile, "Review Sarga test cell", `${choice.toolchainId} · ${choice.evidenceMode}`);
        await chooseDialogButton(portFile, "Run the selected Sarga test cell?", "Approve");
        await assertWebview(portFile, "Sarga Run", 'document.querySelector("article")?.textContent.includes("collision")');

        await testing.openMatrix(matrix);
        const matrixPanel = currentPanel();
        assert.match(String(matrixPanel.evaluate('document.querySelector("article").textContent')), /PT0.5S/u);
        assert.equal(matrixPanel.evaluate('document.querySelector("[data-action=run]")'), null);
        matrixPanel.evaluate('document.querySelector("[data-action=compare]").click()');
        await chooseQuickPickItem(portFile, "Compare Sarga test results with", "course-prior-matrix");
        await until(() => /failed → passed/u.test(vscode.window.activeTextEditor?.document.getText() ?? "") || undefined,
            "saved matrix comparison");
        sdk.verify();
    } finally {
        views.dispose();
    }
}
