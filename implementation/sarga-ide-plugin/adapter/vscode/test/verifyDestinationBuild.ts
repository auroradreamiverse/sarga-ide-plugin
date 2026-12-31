import { strict as assert } from "node:assert";
import { createHash } from "node:crypto";
import * as vscode from "vscode";
import { ReadOnlyViews } from "../src/ReadOnlyViews";
import { OperationPhase } from "../src/SargaProtocol";
import type {
    ActionGrant, ArtefactRef, BuildAction, BuildRunRequest, LaunchRequest, OperationProgress, RunDestination, RunRef, RunSession, TargetRef,
} from "../src/SargaProtocol";
import { VsCodeRunDebugViews } from "../src/VsCodeRunDebugViews";
import { runDestinationKey } from "../src/ContextualLaunchSelection";
import { until } from "./local/EditorPrompts";
import { webviewTabs } from "./local/EditorWebviews";
import { acceptDefaultQuickPickItem, chooseDialogButton, chooseQuickPickItem, dismissQuickInput, fillInputBox } from "./WorkbenchSelection";

export async function verifyDestinationBuild(context: vscode.ExtensionContext, root: vscode.Uri, portFile: string) {
    const target: TargetRef = {
        workspace: { id: "course-packaged", root: root.toString(), revision: 1 },
        module: ":", target: "course", sdk: "sarga", graphFingerprint: "course-build-graph", dialect: "KOTLIN",
    };
    const project: ArtefactRef = {
        target, uri: vscode.Uri.joinPath(root, "Course.uproject").toString(),
        identity: "course-project-digest", receiptId: "course-project", format: "sarga.unreal.project",
    };
    const destination: RunDestination = {
        id: "desktop-packaged", kind: "native", platform: "macos", version: "sdk-0b23a91bea0d", architecture: "arm64",
        capabilities: { available: ["run"], unavailable: {}, revision: "desktop-package-1" },
        launchFormats: ["sarga.artifact.uri"], readiness: [], acceptsArguments: true, prerequisites: [],
    };
    const blocked: RunDestination = { ...destination, id: "unavailable-desktop", prerequisites: [{
        code: "UNREAL_TOOLCHAIN_REQUIRED", severity: "error", message: "Register the Unreal desktop toolchain.",
    }] };
    const standalone: RunDestination = { ...destination, id: "local", kind: "local", launchFormats: [] };
    const action: BuildAction = {
        id: "unreal-package-course", variant: "development", roles: ["client"], platform: destination.platform,
        architecture: destination.architecture, profile: "desktop", toolchain: "unreal", inputRevision: "desktop-bound-input",
        stages: ["compile", "cook", "stage", "package"], prerequisites: [], selectionFingerprint: "course-destination-fingerprint",
        native: { engine: "unreal", engineBaseline: "5.8.4", role: "client", toolchainRevision: "desktop-engine-pin",
            entryIds: [":course-play", ":course-spectate"], inputIds: ["project"] },
    };
    const build: ArtefactRef = {
        target, uri: vscode.Uri.joinPath(root, "Course.zip").toString(), identity: "course-build-digest",
        receiptId: "course-package", format: "sarga.artifact.uri",
    };
    const saved: ArtefactRef = { ...build, launch: { entries: [":course-play"], roles: ["client"],
        variant: action.variant, profile: action.profile } };
    const run: RunRef = { id: "course-client-run", build, role: "client", processId: "7302",
        nativeBinding: { buildFingerprint: build.identity, destinationId: destination.id, roleId: "client", worldId: "/Game/Course" },
        entryId: ":course-play", destinationId: destination.id };
    const installed: RunSession = {
        id: run.id, phase: OperationPhase.Running, roles: [run], logs: [build], outputs: [build], liveLogs: [build.uri], readiness: "ready",
        nativeState: "running", installReceiptId: "course-install", installation: {
            receiptId: "course-install", buildReceiptId: "course-package", inputDigest: build.identity, entryId: ":course-play",
            roleId: "client", destinationId: destination.id, applicationId: "course-client",
        },
    };
    let catalogue: readonly BuildAction[] = [action];
    let projectCurrent = true;
    let discovered = 0;
    let builds = 0;
    let restarts = 0;
    let savedRuns = 0;
    let receiptReads = 0;
    let usingSavedBuild = false;
    let standaloneRuns = 0;
    let destinationsAvailable = true;
    let contextual = false;
    let debugRequested = false;
    const sdk = {
        command: (name: string, callback: (...args: unknown[]) => Promise<void>) =>
            vscode.commands.registerCommand(name, callback),
        async read<T>(method: string, input: unknown): Promise<T> {
            switch (method) {
                case "sarga/run/destinationOptions":
                    assert.deepEqual(input, { target, build: usingSavedBuild ? saved : undefined, role: contextual ? "client" : undefined,
                        entry: contextual ? ":course-play" : undefined });
                    return (destinationsAvailable ? [standalone, blocked, destination] : []) as T;
                case "sarga/artefacts/open":
                    assert.deepEqual(input, saved);
                    receiptReads++;
                    return { ref: saved, metadata: { availability: "current" } } as T;
                case "sarga/build/destinationActions":
                    assert.deepEqual(input, { target, destinationId: destination.id });
                    discovered++;
                    return catalogue as T;
                case "sarga/artefacts/list":
                    assert.deepEqual(input, { target, format: undefined, cursor: undefined });
                    return { revision: "course-project-pins", items: [
                        { ref: { ...project, receiptId: "stale-course" }, metadata: { availability: "stale" } },
                        ...(projectCurrent ? [{ ref: project, metadata: { availability: "current" } }] : []),
                    ] } as T;
                default:
                    throw new Error(`Unexpected SDK request: ${method}`);
            }
        },
        async run<T>(method: string, input: unknown, _title: string, observe?: (update: OperationProgress<T>) => void): Promise<T> {
            if (method === "sarga/run/existing") {
                const launch = input as LaunchRequest;
                assert.deepEqual(launch.build, saved);
                assert.equal(launch.destinationId, destination.id);
                assert.equal(launch.entry, ":course-play");
                assert.deepEqual(launch.roles, ["client"]);
                savedRuns++;
                return { ...installed, roles: [{ ...run, build: saved }] } as T;
            }
            if (method === "sarga/run/rerun") {
                restarts++;
                const request = input as { selection: RunRef; grant: ActionGrant };
                assert.deepEqual(request.selection, run);
                assertGrant(request.grant, target, "run", target.graphFingerprint);
                return installed as T;
            }
            assert.equal(method, "sarga/run/buildAndRun");
            const request = input as BuildRunRequest;
            const { grant: buildGrant, ...buildInput } = request.build;
            if (request.launch.destinationId === standalone.id) {
                standaloneRuns++;
                assert.deepEqual(buildInput, { target, variant: target.target, role: "client", platform: "jvm", architecture: "any",
                    action: "compile" });
                assertGrant(buildGrant, target, "compile", target.graphFingerprint);
                const { grant: launchGrant, ...launch } = request.launch;
                assert.deepEqual(launch, { target, build: undefined, destinationId: standalone.id,
                    variant: target.target, entry: undefined, arguments: [], roles: ["client"], debug: false });
                assertGrant(launchGrant, target, "run", target.graphFingerprint);
                const localBuild = { ...build, uri: vscode.Uri.joinPath(root, "legacy-course.jar").toString(),
                    receiptId: undefined, format: "jar" };
                return { ...installed, id: "legacy-run", roles: [{ ...run, id: "legacy-run", build: localBuild,
                    destinationId: standalone.id, nativeBinding: undefined }], installReceiptId: undefined, installation: undefined } as T;
            }
            builds++;
            assert.deepEqual(buildInput, {
                target, action: action.id, variant: action.variant, role: "client", platform: destination.platform,
                architecture: destination.architecture, profile: "desktop", declaredAction: action,
                inputReceipts: { project }, destinationId: destination.id,
            });
            const { grant: launchGrant, ...launch } = request.launch;
            assert.deepEqual(launch, {
                target, build: undefined, destinationId: destination.id, variant: action.variant,
                entry: ":course-play", arguments: [], roles: ["client"], debug: false,
            });
            const fingerprint = createHash("sha256")
                .update("course-destination-fingerprint7:project14:course-project21:course-project-digest")
                .digest("hex");
            assertGrant(buildGrant, target, action.id, fingerprint);
            assertGrant(launchGrant, target, "run", target.graphFingerprint);
            if (request.debugGrant) {
                debugRequested = true;
                assertGrant(request.debugGrant, target, "debug.attach", target.graphFingerprint);
                observe?.({ operationId: "course-run", sequence: 1, stage: "install", phase: OperationPhase.Running,
                    diagnostics: [], outputs: [build], snapshot: { ...installed, readiness: "waiting" } as T });
                observe?.({ operationId: "course-run", sequence: 2, stage: "ready", phase: OperationPhase.Running,
                    diagnostics: [], outputs: [], snapshot: installed as T });
                return installed as T;
            }
            observe?.({ operationId: "course-run", sequence: 1, stage: "install", phase: OperationPhase.Running,
                outputs: [build], diagnostics: [], snapshot: installed as T });
            return installed as T;
        },
    };
    const output = vscode.window.createOutputChannel("Sarga destination fixture", { log: true });
    const views = new ReadOnlyViews();
    const execution = new VsCodeRunDebugViews(context, sdk, { activeTarget: async () => target }, output, views);
    const bindings = execution.bind();
    try {
        const command = vscode.commands.executeCommand("sarga.buildAndRun", root).then(() => {
            assert.equal(builds, 1, "The selected run must reach SDK admission.");
        });
        await Promise.race([
            (async () => {
                await acceptDefaultQuickPickItem(portFile, "Sarga run destination", destination.id);
                await chooseQuickPickItem(portFile, "Sarga build action", action.id);
            })(),
            command,
        ]);
        await chooseQuickPickItem(portFile, "Sarga build input · project", "course-project");
        await chooseDialogButton(portFile, "Build the selected SDK action?", "Approve");
        await chooseQuickPickItem(portFile, "Launch entry", ":course-play");
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
        await command;

        const restart = vscode.commands.executeCommand("sarga.rerun");
        await chooseQuickPickItem(portFile, "Exact Sarga run", "client · process 7302");
        await chooseDialogButton(portFile, "Rerun the recorded Sarga build?", "Approve");
        await restart;
        assert.equal(restarts, 1);

        const refused = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.buildAndRun", root)),
            /Register the Unreal desktop toolchain/u);
        await chooseQuickPickItem(portFile, "Sarga run destination", blocked.id);
        await refused;
        assert.equal(discovered, 1);

        catalogue = [];
        const missing = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.buildAndRun", root)),
            /no SDK build action/u);
        await chooseQuickPickItem(portFile, "Sarga run destination", destination.id);
        await missing;
        assert.equal(discovered, 2);

        const unableToCook = { code: "UNREAL_TOOLCHAIN_REQUIRED", severity: "error", message: "Verify the Mac package toolchain." };
        catalogue = [{ ...action, prerequisites: [unableToCook] }];
        const refusedBuild = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.buildAndRun", root)),
            /Verify the Mac package toolchain/u);
        await chooseQuickPickItem(portFile, "Sarga run destination", destination.id);
        await chooseQuickPickItem(portFile, "Sarga build action", action.id);
        await refusedBuild;

        catalogue = [action];
        projectCurrent = false;
        const stale = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.buildAndRun", root)),
            /publish the required SDK input receipts/u);
        await chooseQuickPickItem(portFile, "Sarga run destination", destination.id);
        await chooseQuickPickItem(portFile, "Sarga build action", action.id);
        await stale;

        const cancelled = vscode.commands.executeCommand("sarga.buildAndRun", root);
        await chooseQuickPickItem(portFile, "Sarga run destination", standalone.id);
        await fillInputBox(portFile, "Sarga build action", "compile");
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseDialogButton(portFile, "Build the selected target?", "Cancel");
        await cancelled;
        assert.equal(discovered, 4);
        assert.equal(builds, 1);
        assert.equal(standaloneRuns, 0);

        const override = vscode.commands.executeCommand("sarga.buildAndRun", root);
        await chooseQuickPickItem(portFile, "Sarga run destination", standalone.id);
        await fillInputBox(portFile, "Sarga build action", "compile");
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseDialogButton(portFile, "Build the selected target?", "Approve");
        await fillInputBox(portFile, "Runtime role", "client");
        await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
        await override;
        assert.equal(standaloneRuns, 1);
        assert.equal(discovered, 4);

        projectCurrent = true;
        const debug = assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.debugGame", root)),
            /did not start the reviewed debugger role/u);
        await chooseQuickPickItem(portFile, "Sarga debugger startup", "Attach after startup");
        await chooseQuickPickItem(portFile, "Sarga run destination", destination.id);
        await chooseQuickPickItem(portFile, "Sarga build action", action.id);
        await chooseQuickPickItem(portFile, "Sarga build input · project", "course-project");
        await chooseDialogButton(portFile, "Build the selected SDK action?", "Approve");
        await chooseQuickPickItem(portFile, "Launch entry", ":course-play");
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
        await chooseDialogButton(portFile, "Attach after startup", "Approve");
        await debug;
        assert.equal(debugRequested, true);
        assert.equal(builds, 2);

        const cancelDestination = vscode.commands.executeCommand("sarga.buildAndRun", root);
        await dismissQuickInput(portFile, "Sarga run destination");
        await cancelDestination;
        const cancelAction = vscode.commands.executeCommand("sarga.buildAndRun", root);
        await acceptDefaultQuickPickItem(portFile, "Sarga run destination", destination.id);
        await dismissQuickInput(portFile, "Sarga build action");
        await cancelAction;
        const cancelInput = vscode.commands.executeCommand("sarga.buildAndRun", root);
        await acceptDefaultQuickPickItem(portFile, "Sarga run destination", destination.id);
        await chooseQuickPickItem(portFile, "Sarga build action", action.id);
        await dismissQuickInput(portFile, "Sarga build input · project");
        await cancelInput;
        const cancelLaunch = vscode.commands.executeCommand("sarga.buildAndRun", root);
        await acceptDefaultQuickPickItem(portFile, "Sarga run destination", destination.id);
        await chooseQuickPickItem(portFile, "Sarga build action", action.id);
        await chooseQuickPickItem(portFile, "Sarga build input · project", "course-project");
        await chooseDialogButton(portFile, "Build the selected SDK action?", "Approve");
        await chooseQuickPickItem(portFile, "Launch entry", ":course-play");
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Cancel");
        await cancelLaunch;
        assert.equal(builds, 2, "A cancelled package or launch review must leave the SDK idle.");

        contextual = true;
        const game = execution.contextualHandlers().find(([id]) => id === "game.run")?.[1];
        assert.ok(game);
        const choice = {
            label: ":course-play · client", target, role: "client", entryId: ":course-play",
            buildAction: { ...action, inputRevision: "unbound-input", selectionFingerprint: "unbound-source-action" },
            requiresGradlePreparation: false,
        };
        const invocation = {
            selection: { workspace: target.workspace, subject: { target } },
            scope: { workspace: target.workspace }, candidate: choice,
            action: { id: "game.run", label: "Run Game", candidates: [choice] },
        };
        await game(invocation);
        const runView = webviewTabs().find(panel => panel.label === "Sarga Run");
        assert.ok(runView);
        assert.match(String(runView.evaluate('document.querySelector("select[data-choice=destination] option:checked").textContent')),
            /desktop-packaged/u);
        assert.match(String(runView.evaluate('document.querySelector("select[data-choice=build] option:checked").textContent')),
            /unreal-package-course/u);
        runView.evaluate('document.querySelector("button[data-action=run]").click()');
        await chooseQuickPickItem(portFile, "Sarga build input · project", "course-project");
        await chooseDialogButton(portFile, "Build the selected SDK action?", "Approve");
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
        await until(() => builds === 3 ? true : undefined, "destination-bound contextual Run");
        assert.equal(builds, 3, "The contextual route should use the destination-scoped revision and its pinned entry.");
        await context.workspaceState.update(runDestinationKey(target), "retired-profile");
        await game(invocation);
        const unavailable = webviewTabs().find(panel => panel !== runView && panel.label === "Sarga Run");
        assert.ok(unavailable);
        assert.match(String(unavailable.evaluate('document.querySelector("[role=status]").textContent')),
            /retired-profile is unavailable/u);
        assert.equal(unavailable.evaluate('document.querySelector("button[data-action=run]").disabled'), true);
        unavailable.evaluate(`(() => {
            const picker = document.querySelector("select[data-choice=destination]");
            picker.value = Array.from(picker.options).find(option => option.textContent.startsWith("desktop-packaged")).value;
            picker.dispatchEvent(new Event("change", { bubbles: true }));
        })()`);
        await until(() => unavailable.evaluate('!document.querySelector("button[data-action=run]").disabled')
            ? true : undefined, "eligible replacement destination");
        await context.workspaceState.update(runDestinationKey(target), undefined);
        usingSavedBuild = true;
        const savedAction = execution.contextualHandlers().find(([id]) => id === "run.saved-build")?.[1];
        assert.ok(savedAction);
        const savedChoice = { ...choice, buildAction: undefined, evidence: { ref: saved } };
        await savedAction({ ...invocation, candidate: savedChoice,
            action: { id: "run.saved-build", label: "Run Saved Build", candidates: [savedChoice] } });
        const savedView = webviewTabs().find(panel => panel.label === "Sarga Run" &&
            panel.evaluate('document.querySelector("h1").textContent') === "Run Saved Build");
        assert.ok(savedView);
        assert.equal(savedView.evaluate('!!document.querySelector("select[data-choice=build]")'), false);
        assert.match(String(savedView.evaluate('document.body.textContent')), /Receipt · course-package/u);
        savedView.evaluate('document.querySelector("button[data-action=run]").click()');
        await chooseDialogButton(portFile, "Run the selected Sarga target?", "Approve");
        await until(() => savedRuns === 1 ? true : undefined, "launch exact saved receipt");
        assert.equal(receiptReads, 2);
        assert.equal(builds, 3);
        usingSavedBuild = false;
        contextual = false;

        destinationsAvailable = false;
        await assert.rejects(Promise.resolve(vscode.commands.executeCommand("sarga.buildAndRun", root)),
            /SDK has no run destinations/u);
    } finally {
        for (const binding of bindings) binding.dispose();
        views.dispose();
        output.dispose();
    }
}

function assertGrant(grant: ActionGrant, target: TargetRef, action: string, selectionFingerprint: string) {
    assert.ok(grant.confirmation);
    assert.deepEqual({ ...grant, confirmation: undefined }, {
        workspace: target.workspace, action, trusted: true, selectionFingerprint, confirmation: undefined,
    });
}
