import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import {
    ActionGrant, ArtefactRef, BuildAction, BuildOutput, BuildRequest, BuildRunRequest, LaunchRequest, OperationPhase, OperationProgress,
    RunDestination, RunRef, RunSession, TargetRef,
} from "../src/SargaProtocol";
import { VsCodeRunDebugViews } from "../src/VsCodeRunDebugViews";
import {
    acceptDefaultQuickPickItem, assertFocusedQuickPickItem, assertInputValidation, chooseDialogButton, chooseQuickPickItem,
    dismissQuickInput, fillInputBox,
} from "./WorkbenchSelection";

type DapMessage = { type: string; command: string; arguments?: unknown; success?: boolean };

export async function verifyRunDebugHandoff(context: vscode.ExtensionContext, root: vscode.Uri, portFile: string) {
    const target: TargetRef = {
        workspace: { id: "course", root: root.toString(), revision: 1 },
        module: ":", target: "course", sdk: vscode.Uri.joinPath(root, "unavailable-sdk").fsPath,
        graphFingerprint: "course-run-1", dialect: "KOTLIN",
    };
    const build: ArtefactRef = {
        target, uri: vscode.Uri.joinPath(root, "course.splan").toString(),
        identity: "course-reviewed-build", receiptId: "course-build-receipt", format: "sarga-plan-archive",
        launch: { entries: [":course-play"], roles: ["main", "server"], variant: "development", profile: "desktop" },
    };
    const destination: RunDestination = {
        id: "local-desktop", kind: "local-desktop", platform: "linux", version: "21", architecture: "x64",
        capabilities: { available: [], unavailable: {}, revision: "desktop-jvm-21" },
        launchFormats: ["sarga-plan-archive"], readiness: [], acceptsArguments: true, prerequisites: [],
    };
    const main: RunRef = {
        build, id: "course-run", role: "main", destinationId: destination.id, processId: "89126", entryId: ":course-play",
        sdkReview: {
            hostSession: "course-host", hostGeneration: "course-generation", sdkRevision: "sdk-0b23a91bea0d",
            graphRevision: target.graphFingerprint, planId: "course-plan", planRevision: "course-plan-1",
            buildFingerprint: build.identity,
        },
    };
    const server: RunRef = { ...main, role: "server", processId: "89127" };
    const session: RunSession = {
        id: main.id, phase: OperationPhase.Running, roles: [main, server], logs: [], liveLogs: [], outputs: [],
        readiness: "ready",
    };
    let stopped: unknown;
    const launches: LaunchRequest[] = [];
    let built: BuildRequest | undefined;
    let combined: BuildRunRequest | undefined;
    let launchable = true;
    let offerDebugDestination = false;
    let keepBuildCurrent = false;
    let activeTarget: TargetRef | undefined = target;
    const legacy = { ...build, uri: vscode.Uri.joinPath(root, "legacy-course.jar").toString(),
        identity: "legacy-course-sha256", format: "jar", receiptId: undefined, launch: undefined };
    const standalone = { ...destination, id: "local", kind: "local", launchFormats: [] };
    let savedBuild = build;
    const managed = { ...destination, id: "desktop-editor-play", kind: "unreal-editor" };
    const archive: BuildAction = {
        id: "plan-archive", variant: "development", roles: ["main"], platform: "linux", architecture: "x64",
        profile: "desktop", toolchain: "local-jvm", inputRevision: "course-archive-input", stages: ["compile", "package"],
        prerequisites: [], selectionFingerprint: "course-archive-action",
    };
    const sdk = {
        command: (name: string, callback: (...args: unknown[]) => Promise<void>) =>
            vscode.commands.registerCommand(name, callback),
        async read<T>(method: string, input: unknown): Promise<T> {
            if (method === "sarga/build/actions") {
                assert.deepEqual(input, target);
                return [archive] as T;
            }
            if (method === "sarga/artefacts/list") {
                assert.deepEqual(input, { target, format: undefined, cursor: undefined });
                return { revision: "course-receipts-1", items: [
                    { ref: savedBuild, metadata: { availability: keepBuildCurrent ? "current" : "stale" } },
                ] } as T;
            }
            if (method === "sarga/run/destinationOptions") {
                if ((input as { build?: ArtefactRef }).build === legacy) {
                    assert.deepEqual(input, { target, build: legacy, role: "client", entry: undefined });
                    return [standalone] as T;
                }
                if ((input as { build?: ArtefactRef }).build) {
                    assert.deepEqual(input, { target, build, role: "main", entry: ":course-play" });
                } else {
                    assert.deepEqual(input, { target, build: undefined, role: undefined, entry: undefined });
                }
                return (offerDebugDestination ? [destination, managed] : [destination]) as T;
            }
            if (method === "sarga/runtime/inspect") {
                assert.deepEqual(input, { run: server, topics: ["boundary", "process", "source"], recordedReceiptId: undefined });
                return { mode: "live", sequence: 12, revision: "server-checkpoint-12", captureKinds: [] } as T;
            }
            assert.equal(method, "sarga/run/stop");
            assert.equal(stopped, undefined);
            stopped = input;
            return undefined as T;
        },
        async run<T>(method: string, input: unknown, _title: string, observe?: (update: OperationProgress<T>) => void): Promise<T> {
            if (method === "sarga/run/buildAndRun") {
                combined = input as BuildRunRequest;
                return session as T;
            }
            if (method === "sarga/build/start") {
                built = input as BuildRequest;
                if (built.action === archive.id) {
                    assert.equal(built.declaredAction, archive);
                    assert.deepEqual(built.inputReceipts, {});
                    assertGrant(built.grant, target, archive.id, archive.selectionFingerprint);
                }
                const output: BuildOutput = { request: built, primary: launchable ? build : undefined, produced: [build], reused: false };
                observe?.({ operationId: "course-archive", sequence: 1, stage: "package", phase: OperationPhase.Running,
                    diagnostics: [], outputs: [build] });
                return output as T;
            }
            assert.equal(method, "sarga/run/existing");
            launches.push(input as LaunchRequest);
            return session as T;
        },
    };
    const output = vscode.window.createOutputChannel("Sarga run fixture", { log: true });
    const views = new ReadOnlyViews();
    const bindings = new VsCodeRunDebugViews(context, sdk, { activeTarget: async () => activeTarget }, output, views).bind();
    try {
        await assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.stopRun")), /Choose a Sarga process/u);
        const savedRuntime = vscode.commands.executeCommand("sarga.inspectRuntime");
        await dismissQuickInput(portFile, "Sarga runtime inspection");
        await savedRuntime;
        await assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.runExisting", root)),
            /Build a launchable Sarga archive for the selected entry and role first/u);
        keepBuildCurrent = true;
        const cancelRole = vscode.commands.executeCommand("sarga.runExisting", root);
        await chooseQuickPickItem(portFile, "Exact saved build", build.format);
        await dismissQuickInput(portFile, "Runtime role");
        await cancelRole;
        assert.equal(launches.length, 0);
        const cancel = vscode.commands.executeCommand("sarga.debugGame", root);
        await dismissQuickInput(portFile, "Sarga debugger startup");
        await cancel;

        launchable = false;
        const stoppedBuild = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.debugGame", root)),
            /did not publish a launchable Sarga receipt/u);
        await chooseQuickPickItem(portFile, "Sarga debugger startup", "Stop before game starts");
        await chooseQuickPickItem(portFile, "Sarga build action", archive.id);
        await chooseDialogButton(portFile, "Build the selected SDK action?", "Approve");
        await stoppedBuild;

        launchable = true;
        offerDebugDestination = true;
        const stoppedReview = vscode.commands.executeCommand("sarga.debugGame", root);
        await chooseQuickPickItem(portFile, "Sarga debugger startup", "Stop before game starts");
        await chooseQuickPickItem(portFile, "Sarga build action", archive.id);
        await chooseDialogButton(portFile, "Build the selected SDK action?", "Approve");
        await chooseQuickPickItem(portFile, "Runtime role", main.role);
        await chooseQuickPickItem(portFile, "Sarga run destination", managed.id);
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
        await chooseDialogButton(portFile, "Stop before game starts", "Cancel");
        await stoppedReview;
        offerDebugDestination = false;

        const gradle = vscode.commands.executeCommand("sarga.build", root);
        await chooseQuickPickItem(portFile, "Sarga build action", "SDK compile command or Gradle task");
        await fillInputBox(portFile, "Sarga build action", "unregistered shell command");
        await assertInputValidation(portFile, "Sarga build action", "Enter compile or a Gradle task path.");
        await fillInputBox(portFile, "Sarga build action", ":compileSarga");
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseDialogButton(portFile, "Build the selected target?", "Approve");
        await gradle;
        assert.ok(built);
        assert.equal(built.action, ":compileSarga");
        assert.equal(built.platform, "jvm");
        assertGrant(built.grant, target, ":compileSarga");

        const buildAndRun = vscode.commands.executeCommand("sarga.buildAndRun", root);
        await chooseQuickPickItem(portFile, "Sarga run destination", destination.id);
        await chooseQuickPickItem(portFile, "Sarga build action", archive.id);
        await chooseDialogButton(portFile, "Build the selected SDK action?", "Approve");
        await fillInputBox(portFile, "Launch entry", ":course-play");
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
        await buildAndRun;
        assert.ok(combined);
        assert.equal(combined.build.declaredAction, archive);
        assert.equal(combined.build.destinationId, undefined);
        assert.equal(combined.launch.destinationId, destination.id);
        assert.deepEqual(combined.launch.roles, ["main"]);
        assert.equal(combined.launch.entry, ":course-play");
        assertGrant(combined.launch.grant, target, "run");

        const run = vscode.commands.executeCommand("sarga.runExisting", root);
        await chooseQuickPickItem(portFile, "Exact saved build", build.format);
        await chooseQuickPickItem(portFile, "Runtime role", main.role);
        await chooseQuickPickItem(portFile, "Sarga run destination", destination.id);
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
        await run;
        assert.equal(launches.length, 1);
        const { grant, ...selection } = launches[0];
        assertGrant(grant, target, "run");
        assert.deepEqual(selection, {
            target, build, destinationId: destination.id, variant: "development",
            entry: ":course-play", arguments: [], roles: ["main"], debug: false,
        });

        const cancelInspection = vscode.commands.executeCommand("sarga.inspectRuntime");
        await dismissQuickInput(portFile, "Exact Sarga run");
        await cancelInspection;
        const inspect = vscode.commands.executeCommand("sarga.inspectRuntime").then(() => {
            const checkpoint = vscode.window.activeTextEditor?.document;
            assert.equal(checkpoint?.uri.scheme, "sarga-evidence");
            assert.ok(checkpoint?.getText().includes("server-checkpoint-12"));
        });
        await assertFocusedQuickPickItem(portFile, "Exact Sarga run", "main · process 89126");
        await vscode.commands.executeCommand("workbench.action.quickOpenSelectNext");
        await acceptDefaultQuickPickItem(portFile, "Exact Sarga run", "server · process 89127");
        await chooseQuickPickItem(portFile, "Sarga runtime inspection", "Live checkpoint");
        await inspect;
        await vscode.commands.executeCommand("workbench.action.closeActiveEditor");

        await verifyPackagedAttach(portFile, server, target);
        const cancelRerun = vscode.commands.executeCommand("sarga.rerun");
        await chooseQuickPickItem(portFile, "Exact Sarga run", "main · process 89126");
        await chooseDialogButton(portFile, "Rerun the recorded Sarga build?", "Cancel");
        await cancelRerun;
        const stop = vscode.commands.executeCommand("sarga.stopRun");
        await chooseQuickPickItem(portFile, "Exact Sarga run", "main · process 89126");
        await stop;
        assert.deepEqual(stopped, main);

        savedBuild = legacy;
        const olderRun = vscode.commands.executeCommand("sarga.runExisting", root);
        await chooseQuickPickItem(portFile, "Exact saved build", legacy.format);
        await fillInputBox(portFile, "Runtime role", "client");
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseQuickPickItem(portFile, "Sarga run destination", standalone.id);
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
        await olderRun;
        assert.equal(launches.length, 2);
        const { grant: legacyGrant, ...legacyLaunch } = launches[1];
        assertGrant(legacyGrant, target, "run");
        assert.deepEqual(legacyLaunch, { target, build: legacy, destinationId: standalone.id,
            variant: target.target, entry: undefined, arguments: [], roles: ["client"], debug: false });

        activeTarget = undefined;
        for (const command of ["build", "buildAndRun", "runExisting", "debugGame"]) {
            await vscode.commands.executeCommand(`sarga.${command}`, root);
        }
        assert.equal(launches.length, 2);
    } finally {
        for (const binding of bindings) binding.dispose();
        views.dispose();
        output.dispose();
    }
}

async function verifyPackagedAttach(portFile: string, run: RunRef, target: TargetRef) {
    let attach: unknown;
    let initialized = false;
    let rejected = false;
    const monitor = vscode.debug.registerDebugAdapterTrackerFactory("sarga", {
        createDebugAdapterTracker: () => ({
            onWillReceiveMessage(message: DapMessage) {
                if (message.type === "request" && message.command === "attach") attach = message.arguments;
            },
            onDidSendMessage(message: DapMessage) {
                if (message.type === "response" && message.command === "initialize") initialized = message.success === true;
                if (message.type === "response" && message.command === "attach") rejected = message.success === false;
            },
        }),
    });
    try {
        const action = vscode.commands.executeCommand("sarga.attachRuntime").then(
            () => undefined,
            (failure: unknown) => failure,
        );
        await chooseQuickPickItem(portFile, "Exact Sarga run", "server · process 89127");
        await chooseDialogButton(portFile, "Attach to this Sarga process?", "Approve");
        // The packaged DAP initializes and receives the exact approved selection. The fixture has no installed SDK.
        await chooseDialogButton(portFile, "Internal error.", "Cancel");
        const failure = await action;
        if (failure) assert.match(String(failure), /Sarga debug session could not start/u);
        assert.equal(initialized, true);
        assert.equal(rejected, true);
        assert.ok(attach && typeof attach === "object" && "sarga" in attach);
        const { grant, ...selection } = attach.sarga as { grant: ActionGrant };
        assertGrant(grant, target, "debug.attach");
        assert.deepEqual(selection, { run, expectedBuild: run.build.identity });
    } finally {
        monitor.dispose();
    }
}

function assertGrant(grant: ActionGrant, target: TargetRef, action: string, fingerprint = target.graphFingerprint) {
    assert.ok(grant.confirmation);
    assert.deepEqual({ ...grant, confirmation: undefined }, {
        workspace: target.workspace, action, trusted: true,
        selectionFingerprint: fingerprint, confirmation: undefined,
    });
}
