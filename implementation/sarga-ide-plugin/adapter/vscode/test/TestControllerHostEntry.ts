import { strict as assert } from "node:assert";
import { writeFile } from "node:fs/promises";
import * as vscode from "vscode";
import type {
    ActionGrant, ArtefactRef, ArtefactSummary, NativeTestChoice, Page, RunDestination, TargetRef, TestCaseRef, TestRunResult,
} from "../src/SargaProtocol";
import { VsCodeTesting } from "../src/VsCodeTesting";
import { assertTestExplorerItem, chooseDialogButton, chooseQuickPickItem } from "./WorkbenchSelection";

export async function activate(): Promise<void> {
    const result = process.env.SARGA_TEST_CONTROLLER_RESULT;
    const portFile = process.env.SARGA_TEST_EDITOR_PORT_FILE;
    const root = vscode.workspace.workspaceFolders?.[0]?.uri;
    assert.ok(result && portFile && root, "The isolated Test Explorer fixture is missing.");
    try {
        await verifyNativeTestController(root, portFile);
        await writeFile(result, JSON.stringify({ passed: true }));
    } catch (failure) {
        const details = failure instanceof Error ? failure.stack ?? failure.message : String(failure);
        await writeFile(result, JSON.stringify({ passed: false, details }));
    } finally {
        await vscode.commands.executeCommand("workbench.action.quit");
    }
}

async function verifyNativeTestController(root: vscode.Uri, portFile: string): Promise<void> {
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
    const failure: TestRunResult = {
        id: "distance-desktop-run", diagnostics: [], cases: [{
            test: incorrect, destination, status: "failed", build, diagnostics: [diagnostic], evidence: [],
            native: {
                matrixId: "distance-matrix", cellId: "incorrect-distance-main", roleId: "main",
                mode: choice.evidenceMode, assertions: [{ id: "distance-is-correct", passed: false, message: diagnostic.message }],
                logs: [],
            },
        }],
    };
    let active = target;
    let reads = 0;
    let submitted: unknown;
    const sdk = {
        command: (name: string, callback: (...args: unknown[]) => Promise<void>) =>
            vscode.commands.registerCommand(name, callback),
        async read<T>(method: string, input: unknown): Promise<T> {
            ++reads;
            if (method === "sarga/artefacts/list") {
                assert.deepEqual(input, { target, format: undefined, cursor: undefined });
                return inventory as T;
            }
            if (method === "sarga/tests/discoverBuild") {
                assert.deepEqual(input, { target, build });
                return [incorrect] as T;
            }
            assert.equal(method, "sarga/tests/discover");
            assert.deepEqual(input, active);
            return [{ ...incorrect, id: "correct-distance", target: active }] as T;
        },
        async run<T>(method: string, input: unknown): Promise<T> {
            assert.equal(method, "sarga/tests/run");
            assert.equal(submitted, undefined);
            submitted = input;
            return failure as T;
        },
    };
    const log = vscode.window.createOutputChannel("Sarga Test Controller fixture", { log: true });
    const controller = new VsCodeTesting({ activeTarget: async () => active }, sdk, log);
    try {
        const discovering = vscode.commands.executeCommand("sarga.discoverTests", root);
        await chooseQuickPickItem(portFile, "Sarga test discovery source", "jvm-class-archive");
        await discovering;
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

        active = { ...target, workspace: { ...target.workspace, revision: 2 }, graphFingerprint: "distance-tests-2" };
        await vscode.commands.executeCommand("testing.refreshTests");
        await assertTestExplorerItem(portFile, "correct-distance", undefined, incorrect.id);
        assert.equal(reads, 4);
    } finally {
        controller.dispose();
        log.dispose();
    }
}
