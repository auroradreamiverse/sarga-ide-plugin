import { strict as assert } from "node:assert";
import { writeFile } from "node:fs/promises";
import * as vscode from "vscode";
import type {
    ActionGrant, ArtefactRef, ArtefactSummary, NativeTestChoice, OperationProgress, Page, RunDestination, TargetRef, TestCaseRef, TestRunResult,
} from "../src/SargaProtocol";
import { OperationPhase } from "../src/SargaProtocol";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import { VsCodeTesting } from "../src/VsCodeTesting";
import { assertTestExplorerItem, chooseDialogButton, chooseQuickPickItem } from "./WorkbenchSelection";
import { verifyCreativeReviews } from "./verifyCreativeReviews";
import { verifyDeliveryReviews } from "./verifyDeliveryReviews";
import { verifyDestinationBuild } from "./verifyDestinationBuild";
import { verifyEvidenceLinks, verifyScopedResults } from "./verifyEvidenceLinks";
import { verifyProjectReviews } from "./verifyProjectReviews";
import { verifyRunDebugHandoff } from "./verifyRunDebugHandoff";
import { verifyRuntimeCaptureReview } from "./verifyRuntimeCaptureReview";
import { verifyTestAdmission } from "./verifyTestAdmission";
import { verifyWorkflowTransport } from "./verifyWorkflowTransport";

export async function activate(context: vscode.ExtensionContext): Promise<void> {
    const result = process.env.SARGA_TEST_CONTROLLER_RESULT;
    const portFile = process.env.SARGA_TEST_EDITOR_PORT_FILE;
    const root = vscode.workspace.workspaceFolders?.[0]?.uri;
    assert.ok(result && portFile && root, "The isolated Test Explorer fixture is missing.");
    try {
        await verifyCreativeReviews(root, portFile, context.extensionUri);
        await verifyNativeTestController(root, portFile);
        await verifyTestAdmission(root, portFile);
        await verifyDestinationBuild(context, root, portFile);
        await verifyRunDebugHandoff(context, root, portFile);
        await verifyRuntimeCaptureReview(root, portFile);
        await verifyProjectReviews(root, portFile);
        await verifyDeliveryReviews(context, root, portFile);
        await verifyWorkflowTransport(portFile);
        await verifyEvidenceLinks(context, root);
        await verifyScopedResults(root, portFile);
        await writeFile(result, JSON.stringify({ passed: true }));
    } catch (failure) {
        const details = failure instanceof Error ? failure.stack ?? failure.message : String(failure);
        await writeFile(result, JSON.stringify({ passed: false, details }));
    } finally {
        await vscode.commands.executeCommand("workbench.action.quit");
    }
}

export async function verifyNativeTestController(root: vscode.Uri, portFile: string): Promise<void> {
    const target: TargetRef = {
        workspace: { id: "distance", root: root.toString(), revision: 1 },
        module: ":", target: "smoke", sdk: "sarga", graphFingerprint: "distance-tests-1", dialect: "KOTLIN",
    };
    const build: ArtefactRef = {
        target, uri: vscode.Uri.joinPath(root, "smoke.jar").toString(),
        identity: "distance-test-build", receiptId: "distance-build-receipt", format: "jvm-class-archive",
    };
    const destination: RunDestination = {
        id: "local-desktop", kind: "local-desktop", platform: "linux", version: "21", architecture: "x64",
        capabilities: { available: [], unavailable: {}, revision: "desktop-jvm-21" },
        launchFormats: ["jvm-class-archive"], readiness: [], acceptsArguments: true, prerequisites: [],
    };
    const choice: NativeTestChoice = {
        choiceId: "distance-desktop-assertions", toolchainId: "local-jvm", toolchainRevision: "desktop-jvm-21",
        roleIds: ["main"], destinationId: destination.id, destinationKind: destination.kind,
        evidenceMode: "sarga-assertions", platform: "linux", abi: "x64", availability: "supported", prerequisites: [],
    };
    const incorrect: TestCaseRef = {
        id: "incorrect-distance", suite: "units", target, roles: ["main"],
        native: { modes: ["sarga-assertions"], destinationIds: [destination.id], cellChoices: [choice], destinations: [destination] },
    };
    const inventory: Page<ArtefactSummary> = {
        revision: "distance-receipts-1", items: [{ ref: build, metadata: { availability: "current" } }],
    };
    const diagnostic = { code: "ASSERTION_FAILED", severity: "error", message: "Expected 2.5m, observed 25m." };
    const matrix: ArtefactRef = {
        target, uri: vscode.Uri.joinPath(root, "distance-matrix.json").toString(),
        identity: "distance-matrix", receiptId: "distance-matrix-receipt", format: "sarga-test-matrix",
    };
    const failure: TestRunResult = {
        id: "distance-desktop-run", diagnostics: [], cases: [{
            test: incorrect, destination, status: "failed", build, diagnostics: [diagnostic], evidence: [],
            native: {
                matrixId: "distance-matrix", matrixReceipt: matrix, cellId: "incorrect-distance-main", roleId: "main",
                mode: choice.evidenceMode, assertions: [{ id: "distance-is-correct", passed: false, message: diagnostic.message }],
                logs: [],
            },
        }],
    };
    const original = failure.cases[0];
    assert.ok(original.native);
    const passed: TestRunResult = {
        id: "distance-retry-run", diagnostics: [], cases: [{
            ...original, status: "passed", diagnostics: [], native: {
                ...original.native, cellId: "incorrect-distance-main-retry", retryOf: "incorrect-distance-main",
                assertions: [{ id: "distance-is-correct", passed: true }],
            },
        }],
    };
    let active = target;
    let reads = 0;
    let submitted: unknown;
    let retried: unknown;
    let task: TestCaseRef | undefined;
    let taskRequested = false;
    const sdk = {
        command: (name: string, callback: (...args: unknown[]) => Promise<void>) =>
            vscode.commands.registerCommand(name, callback),
        async read<T>(method: string, input: unknown): Promise<T> {
            ++reads;
            if (method === "sarga/artefacts/list") {
                if ((input as { format?: string }).format === "sarga-test-matrix") {
                    assert.deepEqual(input, { target, format: "sarga-test-matrix", cursor: undefined });
                    return { ...inventory, items: [{ ref: matrix, metadata: { availability: "current" } }] } as T;
                }
                assert.deepEqual(input, { target, format: undefined, cursor: undefined });
                return inventory as T;
            }
            if (method === "sarga/tests/discoverBuild") {
                assert.deepEqual(input, { target, build });
                return [incorrect] as T;
            }
            if (method === "sarga/tests/retained") {
                assert.deepEqual(input, matrix);
                return [original] as T;
            }
            assert.equal(method, "sarga/tests/discover");
            assert.deepEqual(input, active);
            task = { id: "correct-distance", suite: "units", target: active, roles: ["main"], gradleTask: ":testDistance" };
            return [task] as T;
        },
        async run<T>(method: string, input: unknown, _title: string, observe?: (update: OperationProgress<T>) => void): Promise<T> {
            if (method === "sarga/tests/rerun") {
                assert.equal(retried, undefined);
                retried = input;
                return passed as T;
            }
            assert.equal(method, "sarga/tests/run");
            if (task) {
                assert.equal(taskRequested, false);
                taskRequested = true;
                const { grant, ...request } = input as { grant: ActionGrant };
                assert.deepEqual(request, { cases: [task], destinations: [] });
                assert.equal(grant.action, "testing.run");
                assert.equal(grant.selectionFingerprint, active.graphFingerprint);
                return { ...passed, cases: [{ ...passed.cases[0], test: task, native: undefined }] } as T;
            }
            assert.equal(submitted, undefined);
            submitted = input;
            observe?.({ operationId: "distance-desktop-run", sequence: 1, stage: "cell", phase: OperationPhase.Running,
                diagnostics: [], outputs: [matrix], snapshot: failure as T });
            throw new Error("The test transport disconnected after the SDK recorded the failed cell.");
        },
    };
    const log = vscode.window.createOutputChannel("Sarga Test Controller fixture", { log: true });
    const views = new ReadOnlyViews();
    const projects = { activeTarget: async () => active };
    let controller = new VsCodeTesting(projects, sdk, log, views);
    const discoverBuild = async () => {
        const discovering = vscode.commands.executeCommand("sarga.discoverTests", root);
        await chooseQuickPickItem(portFile, "Sarga test discovery source", "jvm-class-archive");
        await discovering;
    };
    try {
        await discoverBuild();
        await vscode.commands.executeCommand("workbench.view.extension.test");
        await assertTestExplorerItem(portFile, incorrect.id);

        const running = vscode.commands.executeCommand("testing.runAll");
        await chooseQuickPickItem(portFile, "Review Sarga test cell", "local-jvm · sarga-assertions");
        await chooseDialogButton(portFile, "Run the selected Sarga test cell?", "Approve");
        await running;
        await assertTestExplorerItem(portFile, incorrect.id, "failed");
        assert.ok(submitted && typeof submitted === "object");
        const { grant, ...selection } = submitted as { grant: ActionGrant };
        assert.ok(grant.confirmation);
        assert.deepEqual({ ...grant, confirmation: undefined }, {
            workspace: target.workspace, action: "testing.run", trusted: true,
            selectionFingerprint: target.graphFingerprint, confirmation: undefined,
        });
        assert.deepEqual(selection, {
            cases: [incorrect], build, destinations: [destination], mode: choice.evidenceMode,
            roleIds: choice.roleIds, choiceIds: [choice.choiceId],
        });

        controller.dispose();
        controller = new VsCodeTesting(projects, sdk, log, views);
        await discoverBuild();
        await vscode.commands.executeCommand("workbench.view.extension.test");
        const cancellation = new vscode.CancellationTokenSource();
        try {
            const retry = controller.retryProfile.runHandler(
                new vscode.TestRunRequest(undefined, undefined, controller.retryProfile),
                cancellation.token,
            );
            await chooseQuickPickItem(portFile, "Saved Sarga test matrix", "distance-matrix-receipt");
            await chooseDialogButton(portFile, "Retry the selected Sarga test cell?", "Approve");
            await retry;
        } finally {
            cancellation.dispose();
        }
        await assertTestExplorerItem(portFile, incorrect.id, "passed");
        assert.ok(retried && typeof retried === "object");
        const { grant: retryGrant, selection: retained } = retried as { grant: ActionGrant; selection: unknown };
        assert.ok(retryGrant.confirmation);
        assert.equal(retryGrant.action, "testing.run");
        assert.equal(retryGrant.selectionFingerprint, target.graphFingerprint);
        assert.deepEqual(retryGrant.workspace, target.workspace);
        assert.deepEqual(retained, original);

        active = { ...target, workspace: { ...target.workspace, revision: 2 }, graphFingerprint: "distance-tests-2" };
        await vscode.commands.executeCommand("testing.refreshTests");
        await assertTestExplorerItem(portFile, "correct-distance", undefined, incorrect.id);
        assert.equal(reads, 8);

        const cancel = vscode.commands.executeCommand("testing.runAll");
        await chooseDialogButton(portFile, "Run the selected Sarga test?", "Cancel");
        await cancel;
        assert.equal(taskRequested, false);
        const approved = vscode.commands.executeCommand("testing.runAll");
        await chooseDialogButton(portFile, "Run the selected Sarga test?", "Approve");
        await approved;
        await assertTestExplorerItem(portFile, "correct-distance", "passed");
        assert.equal(taskRequested, true);
    } finally {
        controller.dispose();
        views.dispose();
        log.dispose();
    }
}
