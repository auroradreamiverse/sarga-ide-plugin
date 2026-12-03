import { randomUUID } from "node:crypto";
import * as vscode from "vscode";
import { serverCommand } from "./PackagedServers";
import {
    ActionGrant, ArtefactRef, ArtefactSummary, BuildAction, BuildOutput, BuildRequest, BuildRunRequest,
    LaunchRequest, OperationProgress, Page, RunDestination, RunRef, RunSession, TargetRef,
} from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { VsCodeProjectActions } from "./VsCodeProjectActions";
import { VsCodeTesting } from "./VsCodeTesting";
import { ReadOnlyViews } from "./ReadOnlyViews";

type DebugSelection =
    | { readonly request: BuildRunRequest; readonly role: string }
    | { readonly run: RunRef; readonly expectedBuild: string; readonly grant: ActionGrant };

export class VsCodeRunDebugViews {
    private readonly approvals = new Map<string, { target: TargetRef; selection: DebugSelection }>();
    private readonly observed = new Map<string, RunRef>();

    constructor(
        private readonly context: vscode.ExtensionContext,
        private readonly requests: SargaRequests,
        private readonly projects: VsCodeProjectActions,
        private readonly output: vscode.LogOutputChannel,
        private readonly views: ReadOnlyViews,
    ) {}

    bind(): vscode.Disposable[] {
        return [
            this.requests.command("sarga.build", location => this.build(location)),
            this.requests.command("sarga.buildAndRun", location => this.buildAndRun(location, false)),
            this.requests.command("sarga.runExisting", location => this.runExisting(location)),
            this.requests.command("sarga.debugGame", location => this.buildAndRun(location, true)),
            this.requests.command("sarga.attachRuntime", () => this.attach()),
            this.requests.command("sarga.stopRun", () => this.stop()),
            this.requests.command("sarga.rerun", () => this.rerun()),
            this.requests.command("sarga.inspectRuntime", () => this.runtime(false)),
            this.requests.command("sarga.captureRuntime", () => this.runtime(true)),
            vscode.debug.registerDebugAdapterDescriptorFactory("sarga", {
                createDebugAdapterDescriptor: session => {
                    if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before debugging a Sarga run.");
                    const approval = session.configuration.sargaApproval;
                    const entered = typeof approval === "string" ? this.approvals.get(approval) : undefined;
                    if (!entered || session.configuration.sarga !== entered.selection) {
                        // VS Code can clone configurations in transit. Resolve the host-owned token separately.
                        if (!entered || JSON.stringify(session.configuration.sarga) !== JSON.stringify(entered.selection)) {
                            throw new Error("Start the debug session from a reviewed Sarga Run and Debug action.");
                        }
                    }
                    const executable = serverCommand(this.context, "debug-protocol", ["--target", JSON.stringify(entered.target)]);
                    return new vscode.DebugAdapterExecutable(executable.command, executable.args);
                },
            }),
            new VsCodeTesting(this.projects, this.requests, this.output),
        ];
    }

    private async build(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        const request = target && await this.chooseBuild(target);
        if (!request) return;
        this.output.show(true);
        const published = new Set<string>();
        const publish = (outputs: readonly ArtefactRef[]) => {
            for (const ref of outputs) {
                const id = ref.receiptId ?? `${ref.uri}\0${ref.identity}`;
                if (published.has(id)) continue;
                published.add(id);
                this.receipts([ref]);
            }
        };
        const result = await this.requests.run<BuildOutput>("sarga/build/start", request, "Building Sarga target",
            update => publish(update.outputs));
        publish(result.produced);
    }

    private async chooseBuild(target: TargetRef, destination?: RunDestination): Promise<BuildRequest | undefined> {
        const catalogue = await this.requests.read<readonly BuildAction[]>("sarga/build/actions", target);
        const native = destination
            ? catalogue.filter(action => action.id === "plan-archive" && destination.launchFormats.includes("sarga-plan-archive"))
            : catalogue;
        if (destination && !native.length) throw new Error("The selected target has no SDK build action for this launch format.");
        if (!native.length) return this.buildRequest(target);
        const options: Array<vscode.QuickPickItem & { action?: BuildAction }> = native.map(action => ({
            label: action.id,
            description: `${action.variant} · ${action.platform} · ${action.architecture} · ${action.profile}`,
            detail: `${action.roles.join(", ")} · ${action.toolchain} · ${action.stages.join(" → ")}`,
            action,
        }));
        if (!destination) options.push({ label: "SDK compile command or Gradle task" });
        const chosen = await vscode.window.showQuickPick(options, { title: "Sarga build action" });
        if (!chosen) return undefined;
        const action = chosen.action;
        if (!action) return this.buildRequest(target);
        if (action.prerequisites.length) throw new Error(action.prerequisites.map(item => item.message).join("\n"));
        const role = action.roles[0];
        if (!role) throw new Error("The SDK did not return a role for this build.");
        const grant = await reviewGrant(target.workspace, action.id, action.selectionFingerprint,
            "Build the selected SDK action?", `${target.module} · ${target.target}\n${chosen.description}\n${chosen.detail}\n${action.inputRevision}`);
        return grant && {
            target, action: action.id, variant: action.variant, role, platform: action.platform,
            architecture: action.architecture, profile: action.profile, declaredAction: action, grant,
        };
    }

    private async buildAndRun(location: unknown, debug: boolean): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const destination = await this.destination(target, undefined, debug);
        if (!destination) return;
        const build = destination.launchFormats.length
            ? await this.chooseBuild(target, destination)
            : await this.buildRequest(target, destination);
        if (!build) return;
        const launch = await this.launchRequest(target, destination, debug, undefined, build.declaredAction);
        if (!launch) return;
        if (debug) {
            const role = launch.roles[0];
            if (!role) return;
            const debugGrant = await reviewGrant(target.workspace, "debug.attach", target.graphFingerprint,
                "Attach a debugger to this launch?", `${target.target} · ${destination.id} · ${role}`);
            if (debugGrant) await this.debug(target, "launch", { request: { build, launch, debugGrant }, role });
        } else {
            const selection: BuildRunRequest = { build, launch };
            const session = await this.requests.run<RunSession>("sarga/run/buildAndRun", selection, "Building and running Sarga",
                update => this.observe(update));
            this.record(session);
        }
    }

    private async runExisting(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        await this.launchSaved(target);
    }

    private async launchSaved(target: TargetRef): Promise<void> {
        const page = await this.requests.read<Page<ArtefactSummary>>("sarga/artefacts/list", { target });
        const builds = page.items.filter(({ ref }) =>
            ref.launch || (!ref.receiptId && (ref.format === "jar" || ref.format === "splan")),
        );
        if (!builds.length) throw new Error("Build a launchable Sarga archive first.");
        const chosen = await vscode.window.showQuickPick(builds.map(({ ref }) => ({
            label: ref.format, description: ref.uri, detail: ref.identity, ref,
        })), { title: "Exact saved build" });
        if (!chosen) return;
        const destination = await this.destination(target, chosen.ref);
        if (!destination) return;
        const request = await this.launchRequest(target, destination, false, chosen.ref);
        if (!request) return;
        const session = await this.requests.run<RunSession>("sarga/run/existing", request, "Running saved Sarga build",
            update => this.observe(update));
        this.record(session);
    }

    private async attach(): Promise<void> {
        const run = await this.pickRun();
        const target = run?.build.target;
        if (!run || !target) return;
        const grant = await reviewGrant(target.workspace, "debug.attach", target.graphFingerprint,
            "Attach to this Sarga process?", `${run.id} · ${run.role} · ${run.processId}`);
        if (grant) await this.debug(target, "attach", { run, expectedBuild: run.build.identity, grant });
    }

    private async stop(): Promise<void> {
        const run = await this.pickRun();
        if (!run || !vscode.workspace.isTrusted) return;
        await this.requests.read("sarga/run/stop", run);
    }

    private async rerun(): Promise<void> {
        const run = await this.pickRun();
        const target = run?.build.target;
        if (!run || !target) return;
        const grant = await reviewGrant(target.workspace, "run", target.graphFingerprint,
            "Rerun the recorded Sarga build?", `${run.build.identity} · ${run.destinationId} · ${run.role}`);
        if (!grant) return;
        const session = await this.requests.run<RunSession>("sarga/run/rerun", { selection: run, grant }, "Rerunning Sarga",
            update => this.observe(update));
        this.record(session);
    }

    private async runtime(capture: boolean): Promise<void> {
        const run = await this.pickRun();
        const target = run?.build.target;
        if (!run || !target) return;
        if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before querying a running Sarga process.");
        const world = await vscode.window.showInputBox({ title: "Runtime world", placeHolder: "Use the selected run's active world" });
        if (world === undefined) return;
        const topics = await vscode.window.showQuickPick([
            "camera", "mesh", "material", "lighting", "animation", "effects", "ui", "gameplay",
        ], { title: "Runtime inspection scope", canPickMany: true });
        if (!topics) return;
        const query = { run, world: world || undefined, topics };
        if (!capture) {
            const observation = await this.requests.read("sarga/runtime/inspect", query);
            await this.views.open("Sarga runtime observation", JSON.stringify(observation, null, 2));
            return;
        }
        const kind = await vscode.window.showQuickPick(["screenshot", "recording", "frame-capture", "profile"], {
            title: "Runtime evidence",
        });
        if (!kind) return;
        const grant = await reviewGrant(target.workspace, "inspection.capture", target.graphFingerprint,
            "Capture evidence for this runtime?", `${run.id} · ${run.role} · ${kind}`);
        if (!grant) return;
        const evidence = await this.requests.run("sarga/runtime/capture", { query, kind, grant }, "Capturing runtime evidence");
        await this.views.open("Sarga runtime evidence", JSON.stringify(evidence, null, 2));
    }

    private async debug(target: TargetRef, request: "launch" | "attach", selection: DebugSelection): Promise<void> {
        const token = randomUUID();
        this.approvals.set(token, { target, selection });
        try {
            const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.parse(target.workspace.root));
            const started = await vscode.debug.startDebugging(folder, {
                type: "sarga", name: `Sarga · ${target.target}`, request, sarga: selection, sargaApproval: token,
            });
            if (!started) throw new Error("The Sarga debug session could not start.");
        } finally {
            this.approvals.delete(token);
        }
    }

    private async buildRequest(target: TargetRef, destination?: RunDestination): Promise<BuildRequest | undefined> {
        const action = await vscode.window.showInputBox({
            title: "Sarga build action", value: "compile", prompt: "SDK compile or a declared Gradle task path",
            validateInput: value => value === "compile" || value.startsWith(":") ? undefined : "Enter compile or a Gradle task path.",
        });
        if (!action) return undefined;
        const sdk = action === "compile";
        const platform = sdk ? "jvm" : destination?.platform ?? "jvm";
        const architecture = sdk ? "any" : destination?.architecture ?? "any";
        const grant = await reviewGrant(target.workspace, action, target.graphFingerprint, "Build the selected target?",
            `${target.module} · ${target.target}\n${action} · ${platform} · ${architecture}`);
        if (!grant) return undefined;
        return { target, variant: target.target, role: "client", platform, architecture, action, grant };
    }

    private async launchRequest(
        target: TargetRef, destination: RunDestination, debug: boolean, build?: ArtefactRef, action?: BuildAction,
    ): Promise<LaunchRequest | undefined> {
        const roles = build?.launch?.roles ?? action?.roles;
        const role = roles ? await this.selectLaunchValue(roles, "Runtime role")
            : await vscode.window.showInputBox({ title: "Runtime role", value: "client" });
        if (!role?.trim()) return undefined;
        const entries = build?.launch?.entries;
        const entry = entries ? await this.selectLaunchValue(entries, "Launch entry")
            : action ? await vscode.window.showInputBox({
                title: "Launch entry", prompt: "Leave empty to use the archive's single entry.",
            }) : "";
        if (entry === undefined) return undefined;
        const grant = await reviewGrant(target.workspace, "run", target.graphFingerprint, "Run the selected Sarga target?",
            [`${destination.id} · ${destination.platform}`, role.trim(), entry, build?.identity].filter(Boolean).join("\n"));
        if (!grant) return undefined;
        return {
            target, build, destinationId: destination.id, variant: build?.launch?.variant ?? action?.variant ?? target.target,
            entry: entry.trim() || undefined, arguments: [], roles: [role.trim()], debug, grant,
        };
    }

    private async selectLaunchValue(values: readonly string[], title: string): Promise<string | undefined> {
        return values.length === 1 ? values[0] : vscode.window.showQuickPick(values, { title });
    }

    private async destination(target: TargetRef, build?: ArtefactRef, legacyOnly = false): Promise<RunDestination | undefined> {
        const choices = legacyOnly
            ? await this.requests.read<readonly RunDestination[]>("sarga/run/destinations", target)
            : await this.requests.read<readonly RunDestination[]>("sarga/run/destinationOptions", { target, build });
        if (!choices.length) throw new Error("The installed SDK has no run destinations for this target.");
        const selected = (await vscode.window.showQuickPick(choices.map(destination => ({
            label: destination.id, description: `${destination.platform} · ${destination.kind}`,
            detail: [destination.architecture, destination.version, ...destination.prerequisites.map(item => item.message)].join(" · "),
            destination,
        })), { title: "Sarga run destination" }))?.destination;
        const errors = selected?.prerequisites.filter(item => item.severity === "error") ?? [];
        if (errors.length) throw new Error(errors.map(item => item.message).join("\n"));
        return selected;
    }

    private observe(update: OperationProgress<RunSession>): void {
        if (update.snapshot) this.record(update.snapshot);
        this.receipts(update.outputs);
    }

    private record(session: RunSession): void {
        for (const role of session.roles) this.observed.set(`${role.id}\0${role.role}\0${role.processId}`, role);
        this.receipts(session.logs);
        if (session.readiness) this.output.info(`Runtime readiness · ${session.readiness}`);
        for (const uri of session.liveLogs) this.output.info(uri);
    }

    private async pickRun(): Promise<RunRef | undefined> {
        const runs = [...this.observed.values()];
        if (!runs.length) throw new Error("Choose a Sarga process from a recorded run.");
        return (await vscode.window.showQuickPick(runs.map(run => ({
            label: `${run.role} · ${run.processId}`, description: run.destinationId, detail: run.id, run,
        })), { title: "Exact Sarga run" }))?.run;
    }

    private receipts(receipts: readonly ArtefactRef[]): void {
        for (const result of receipts) this.output.info(`${result.format} · ${result.uri} · ${result.identity}`);
    }
}
