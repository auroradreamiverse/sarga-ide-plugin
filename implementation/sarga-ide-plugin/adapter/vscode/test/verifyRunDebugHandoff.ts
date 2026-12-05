import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import {
    ActionGrant, ArtefactRef, LaunchRequest, OperationPhase, RunDestination, RunRef, RunSession, TargetRef,
} from "../src/SargaProtocol";
import { VsCodeRunDebugViews } from "../src/VsCodeRunDebugViews";
import { chooseDialogButton, chooseQuickPickItem } from "./WorkbenchSelection";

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
    let launched: LaunchRequest | undefined;
    const sdk = {
        command: (name: string, callback: (...args: unknown[]) => Promise<void>) =>
            vscode.commands.registerCommand(name, callback),
        async read<T>(method: string, input: unknown): Promise<T> {
            if (method === "sarga/artefacts/list") {
                assert.deepEqual(input, { target, format: undefined, cursor: undefined });
                return { revision: "course-receipts-1", items: [{ ref: build, metadata: { availability: "current" } }] } as T;
            }
            if (method === "sarga/run/destinationOptions") {
                assert.deepEqual(input, { target, build, role: "main", entry: ":course-play" });
                return [destination] as T;
            }
            assert.equal(method, "sarga/run/stop");
            assert.equal(stopped, undefined);
            stopped = input;
            return undefined as T;
        },
        async run<T>(method: string, input: unknown): Promise<T> {
            assert.equal(method, "sarga/run/existing");
            assert.equal(launched, undefined);
            launched = input as LaunchRequest;
            return session as T;
        },
    };
    const output = vscode.window.createOutputChannel("Sarga run fixture", { log: true });
    const views = new ReadOnlyViews();
    const bindings = new VsCodeRunDebugViews(context, sdk, { activeTarget: async () => target }, output, views).bind();
    try {
        const run = vscode.commands.executeCommand("sarga.runExisting", root);
        await chooseQuickPickItem(portFile, "Exact saved build", build.format);
        await chooseQuickPickItem(portFile, "Runtime role", main.role);
        await chooseQuickPickItem(portFile, "Sarga run destination", destination.id);
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
        await run;
        assert.ok(launched);
        const { grant, ...selection } = launched;
        assertGrant(grant, target, "run");
        assert.deepEqual(selection, {
            target, build, destinationId: destination.id, variant: "development",
            entry: ":course-play", arguments: [], roles: ["main"], debug: false,
        });

        await verifyPackagedAttach(portFile, server, target);
        const stop = vscode.commands.executeCommand("sarga.stopRun");
        await chooseQuickPickItem(portFile, "Exact Sarga run", "main · process 89126");
        await stop;
        assert.deepEqual(stopped, main);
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

function assertGrant(grant: ActionGrant, target: TargetRef, action: string) {
    assert.ok(grant.confirmation);
    assert.deepEqual({ ...grant, confirmation: undefined }, {
        workspace: target.workspace, action, trusted: true,
        selectionFingerprint: target.graphFingerprint, confirmation: undefined,
    });
}
