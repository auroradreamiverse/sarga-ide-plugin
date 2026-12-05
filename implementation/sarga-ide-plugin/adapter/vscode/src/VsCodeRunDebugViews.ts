import { createHash, randomUUID } from "node:crypto";
import * as vscode from "vscode";
import type { ContextualActionCandidate } from "./ActionContextProtocol";
import { readSavedArtefacts } from "./SavedArtefacts";
import { serverCommand } from "./PackagedServers";
import {
    ActionGrant, ArtefactRef, BuildAction, BuildOutput, BuildRequest, BuildRunRequest,
    LaunchRequest, OperationPhase, OperationProgress, RunDestination, RunRef, RunSession, TargetRef,
} from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { VsCodeProjectActions } from "./VsCodeProjectActions";
import { VsCodeTesting } from "./VsCodeTesting";
import { ReadOnlyViews } from "./ReadOnlyViews";
import { sameTreeTarget } from "./VsCodeProjectTree";
import { VsCodeRuntimeInspection } from "./VsCodeRuntimeInspection";

type LaunchInputs = { readonly role: string; readonly entry?: string };

type DebugSelection = {
    readonly run: RunRef;
    readonly expectedBuild: string;
    readonly grant: ActionGrant;
    readonly world?: string;
};

type DebugSnapshot = { readonly run: RunRef };
type DebugSessionAdoption = { readonly snapshot: DebugSnapshot; readonly grant: ActionGrant };

export class VsCodeRunDebugViews {
    private readonly approvals = new Map<string, {
        target: TargetRef;
        selection: DebugSelection | DebugSessionAdoption;
        request: "launch" | "attach";
    }>();
    private readonly observed = new Map<string, RunRef>();
    private readonly debugRuns = new Map<string, RunRef>();
    private readonly running = new Map<string, RunSession>();
    private readonly runningOperations = new Map<string, string>();
    private readonly installs = new Set<string>();
    private readonly inspection: VsCodeRuntimeInspection;

    constructor(
        private readonly context: vscode.ExtensionContext,
        private readonly requests: Pick<SargaRequests, "command" | "read" | "run">,
        private readonly projects: Pick<VsCodeProjectActions, "activeTarget">,
        private readonly output: vscode.LogOutputChannel,
        views: ReadOnlyViews,
        private readonly onRunsChanged: (target: TargetRef) => void = () => {},
    ) {
        this.inspection = new VsCodeRuntimeInspection(requests, views);
    }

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
                    if (!entered || entered.request !== session.configuration.request ||
                        JSON.stringify(session.configuration.sarga) !== JSON.stringify(entered.selection)) {
                        throw new Error("Start the debug session from a reviewed Sarga Run and Debug action.");
                    }
                    const executable = serverCommand(this.context, "debug-protocol", ["--target", JSON.stringify(entered.target)]);
                    const run = "snapshot" in entered.selection ? entered.selection.snapshot.run : entered.selection.run;
                    this.debugRuns.set(session.id, run);
                    return new vscode.DebugAdapterExecutable(executable.command, executable.args);
                },
            }),
            vscode.debug.onDidTerminateDebugSession(session => { this.debugRuns.delete(session.id); }),
            new VsCodeTesting(this.projects, this.requests, this.output),
        ];
    }

    private async build(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        const request = target && await this.chooseBuild(target);
        if (!request) return;
        await this.executeBuild(request);
    }

    async buildContext(choice: ContextualActionCandidate): Promise<void> {
        const { target, buildAction, requiresGradlePreparation, diagnostic } = choice;
        if (diagnostic) throw new Error(diagnostic.message);
        if (!target) throw new Error("Select the target that owns this build action.");
        if (requiresGradlePreparation) throw new Error("Resolve dependencies for this target before reviewing the build.");
        if (!buildAction) {
            const request = await this.buildRequest(target);
            if (request) await this.executeBuild(request);
            return;
        }
        const role = choice.role ?? (buildAction.roles.length === 1 ? buildAction.roles[0] :
            await vscode.window.showQuickPick(buildAction.roles, { title: "Sarga build role" }));
        if (!role) return;
        const request = await this.reviewDeclaredBuild(target, buildAction, role,
            choice.destination && nativeBuildDestination(choice.destination) ? choice.destination.id : undefined);
        if (request) await this.executeBuild(request);
    }

    activeDebugRun(): RunRef | undefined {
        const session = vscode.debug.activeDebugSession;
        return session?.type === "sarga" ? this.debugRuns.get(session.id) : undefined;
    }

    async inspectContext(run: RunRef): Promise<void> {
        if (!run.build.target) throw new Error("Select a Sarga run with a current target.");
        await this.inspection.show(run, run.build.target, false);
    }

    private async executeBuild(request: BuildRequest): Promise<BuildOutput> {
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
        return result;
    }

    private async chooseBuild(target: TargetRef, destination?: RunDestination): Promise<BuildRequest | undefined> {
        const destinationId = destination && nativeBuildDestination(destination) ? destination.id : undefined;
        const catalogue = destinationId
            ? await this.requests.read<readonly BuildAction[]>("sarga/build/destinationActions", { target, destinationId })
            : await this.requests.read<readonly BuildAction[]>("sarga/build/actions", target);
        const native = destination && !destinationId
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
        const role = action.roles[0];
        if (!role) throw new Error("The SDK did not return a role for this build.");
        return this.reviewDeclaredBuild(target, action, role, destinationId);
    }

    private async reviewDeclaredBuild(
        target: TargetRef, action: BuildAction, role: string, destinationId?: string,
    ): Promise<BuildRequest | undefined> {
        if (action.prerequisites.length) throw new Error(action.prerequisites.map(item => item.message).join("\n"));
        if (!action.roles.includes(role)) throw new Error("The selected build does not declare this role.");
        const inputReceipts = await this.buildInputs(target, action);
        if (!inputReceipts) return undefined;
        const game = action.native;
        const lines = [
            `${target.module} · ${target.target}`,
            `${action.variant} · ${action.platform} · ${action.architecture} · ${action.profile}`,
            `${role} · ${action.toolchain} · ${action.stages.join(" → ")}`, action.inputRevision,
            game && `${game.engineBaseline} · ${game.toolchainRevision}`,
            ...Object.entries(inputReceipts).map(([slot, receipt]) => `${slot} · ${receipt.receiptId} · ${receipt.identity}`),
        ];
        const grant = await reviewGrant(target.workspace, action.id, buildFingerprint(action, inputReceipts),
            "Build the selected SDK action?", lines.filter(Boolean).join("\n"));
        return grant && {
            target, action: action.id, variant: action.variant, role, platform: action.platform,
            architecture: action.architecture, profile: action.profile, declaredAction: action, inputReceipts, destinationId, grant,
        };
    }

    private async buildInputs(target: TargetRef, action: BuildAction): Promise<Record<string, ArtefactRef> | undefined> {
        const slots = action.native?.inputIds ?? [];
        if (slots.length === 0) return {};
        const current = (await readSavedArtefacts(this.requests, target))
            .filter(({ ref, metadata }) => ref.receiptId && metadata.availability === "current");
        if (current.length === 0) throw new Error("Run the producing stage to publish the required SDK input receipts.");
        const inputs: Array<[string, ArtefactRef]> = [];
        for (const slot of slots) {
            const chosen = await vscode.window.showQuickPick(current.map(({ ref }) => ({
                label: ref.receiptId ?? ref.format,
                description: ref.format,
                detail: ref.uri,
                ref,
            })), { title: `Sarga build input · ${slot}` });
            if (!chosen) return undefined;
            inputs.push([slot, chosen.ref]);
        }
        return Object.fromEntries(inputs);
    }

    private async buildAndRun(location: unknown, debug: boolean): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const mode = debug ? await vscode.window.showQuickPick([
            { label: "Stop before game starts", action: "debug.launch" },
            { label: "Attach after startup", action: "debug.attach" },
        ], { title: "Sarga debugger startup" }) : undefined;
        if (debug && !mode) return;
        if (mode?.action === "debug.launch") {
            await this.buildForDebug(target);
            return;
        }
        const destination = await this.destination(target, undefined, debug);
        if (!destination) return;
        const build = nativeBuildDestination(destination) || destination.launchFormats.length
            ? await this.chooseBuild(target, destination)
            : await this.buildRequest(target, destination);
        if (!build) return;
        const inputs = await this.launchInputs(undefined, build.declaredAction);
        if (!inputs) return;
        const launch = await this.launchRequest(target, destination, inputs, undefined, build.declaredAction);
        if (!launch) return;
        if (debug) {
            const role = launch.roles[0];
            if (!role) return;
            const debugGrant = await reviewGrant(target.workspace, "debug.attach", target.graphFingerprint,
                "Attach after startup", `${target.target} · ${destination.id} · ${role}`);
            if (!debugGrant) return;
            const request = { build, launch, debugGrant };
            const run = await this.startRunForDebugger(request, role);
            await this.debug(run, target, debugGrant);
        } else {
            const selection: BuildRunRequest = { build, launch };
            const session = await this.requests.run<RunSession>("sarga/run/buildAndRun", selection, "Building and running Sarga",
                update => this.observe(update));
            this.record(session);
        }
    }

    private async buildForDebug(target: TargetRef): Promise<void> {
        const build = await this.chooseBuild(target);
        if (!build) return;
        const { primary } = await this.executeBuild(build);
        if (!primary?.launch) throw new Error("The selected build did not publish a launchable Sarga receipt.");
        const inputs = await this.launchInputs(primary);
        const destination = inputs && await this.destination(target, primary, true, inputs);
        if (!inputs || !destination) return;
        const launch = await this.launchRequest(target, destination, inputs, primary);
        if (!launch) return;
        const detail = `${target.target} · ${destination.id} · ${inputs.role}\n${primary.identity}`;
        const debugGrant = await reviewGrant(target.workspace, "debug.launch", target.graphFingerprint,
            "Stop before game starts", detail);
        if (debugGrant) {
            const selection = { request: { build, launch, debugGrant }, role: inputs.role };
            const stopped = await this.requests.run<DebugSnapshot>("sarga/debug/launch", selection, "Starting Sarga debugger");
            this.observed.set(this.runKey(stopped.run), stopped.run);
            try {
                await this.startDebugger(target, { snapshot: stopped, grant: debugGrant },
                    "launch", `Sarga · ${target.target} · ${inputs.role}`);
            } catch (error) {
                try {
                    await this.requests.read<void>("sarga/run/stop", stopped.run);
                } finally {
                    this.observed.delete(this.runKey(stopped.run));
                }
                throw error;
            }
        }
    }

    private startRunForDebugger(request: BuildRunRequest, role: string): Promise<RunRef> {
        return new Promise((ready, failed) => {
            let handedOff = false;
            const run = this.requests.run<RunSession>("sarga/run/buildAndRun", request, "Starting Sarga game for debugging",
                update => {
                    this.observe(update);
                    const snapshot = update.snapshot;
                    if (handedOff || snapshot?.phase !== OperationPhase.Running ||
                        (snapshot.readiness !== "ready" && snapshot.readiness !== "unavailable")) return;
                    const selected = snapshot.roles.filter(candidate => candidate.role === role && candidate.sdkReview);
                    if (selected.length !== 1) return;
                    handedOff = true;
                    ready(selected[0]);
                });
            void run.then(snapshot => {
                this.record(snapshot);
                if (!handedOff) failed(new Error("The SDK did not start the reviewed debugger role."));
            }).catch(error => {
                if (!handedOff) failed(error);
                else if (!(error instanceof vscode.CancellationError)) {
                    this.output.error(error instanceof Error ? error.message : String(error));
                }
            });
        });
    }

    private async runExisting(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        await this.launchSaved(target);
    }

    private async launchSaved(target: TargetRef): Promise<void> {
        const receipts = await readSavedArtefacts(this.requests, target);
        const builds = receipts.filter(({ ref, metadata }) =>
            (!metadata.availability || metadata.availability === "current") &&
            (ref.launch || (!ref.receiptId && (ref.format === "jar" || ref.format === "splan"))),
        );
        if (!builds.length) throw new Error("Build a launchable Sarga archive first.");
        const chosen = await vscode.window.showQuickPick(builds.map(({ ref }) => ({
            label: ref.format, description: ref.uri, detail: ref.identity, ref,
        })), { title: "Exact saved build" });
        if (!chosen) return;
        const inputs = await this.launchInputs(chosen.ref);
        if (!inputs) return;
        const destination = await this.destination(target, chosen.ref, false, inputs);
        if (!destination) return;
        const request = await this.launchRequest(target, destination, inputs, chosen.ref);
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
            "Attach to this Sarga process?", `${runLabel(run)} · ${runLocation(run)}`);
        if (grant) await this.debug(run, target, grant);
    }

    private async stop(): Promise<void> {
        const run = await this.pickRun();
        if (!run || !vscode.workspace.isTrusted) return;
        await this.requests.read("sarga/run/stop", run);
        const session = this.running.get(run.id);
        if (session) this.updateRunning(session.id, { ...session, roles: session.roles.filter(role => role.role !== run.role) });
    }

    private async rerun(): Promise<void> {
        const run = await this.pickRun();
        const target = run?.build.target;
        if (!run || !target) return;
        const grant = await reviewGrant(target.workspace, "run", target.graphFingerprint,
            "Rerun the recorded Sarga build?", `${run.build.identity} · ${runLabel(run)} · ${runLocation(run)}`);
        if (!grant) return;
        const session = await this.requests.run<RunSession>("sarga/run/rerun", { selection: run, grant }, "Rerunning Sarga",
            update => this.observe(update));
        this.record(session);
    }

    private async runtime(capture: boolean): Promise<void> {
        const run = capture || this.observed.size ? await this.pickRun() : undefined;
        if (!run && (capture || this.observed.size)) return;
        const target = run?.build.target ?? await this.projects.activeTarget();
        if (target) await this.inspection.show(run, target, capture);
    }

    private async debug(run: RunRef, target: TargetRef, grant: ActionGrant): Promise<void> {
        const selection: DebugSelection = { run, expectedBuild: run.build.identity, grant, world: run.nativeBinding?.worldId };
        await this.startDebugger(target, selection, "attach", `Sarga · ${target.target} · ${runLabel(run)}`);
    }

    private async startDebugger(
        target: TargetRef, selection: DebugSelection | DebugSessionAdoption, request: "launch" | "attach", name: string,
    ): Promise<void> {
        const token = randomUUID();
        this.approvals.set(token, { target, selection, request });
        try {
            const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.parse(target.workspace.root));
            const started = await vscode.debug.startDebugging(folder, {
                type: "sarga", name, request,
                sarga: selection, sargaApproval: token,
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

    private async launchInputs(build?: ArtefactRef, action?: BuildAction): Promise<LaunchInputs | undefined> {
        const roles = build?.launch?.roles ?? action?.roles;
        const role = roles ? await this.selectLaunchValue(roles, "Runtime role")
            : await vscode.window.showInputBox({ title: "Runtime role", value: "client" });
        if (!role?.trim()) return undefined;
        const entries = build?.launch?.entries ?? action?.native?.entryIds;
        const entry = entries ? await this.selectLaunchValue(entries, "Launch entry")
            : action ? await vscode.window.showInputBox({
                title: "Launch entry", prompt: "Leave empty to use the archive's single entry.",
            }) : "";
        return entry === undefined ? undefined : { role: role.trim(), entry: entry.trim() || undefined };
    }

    private async launchRequest(
        target: TargetRef, destination: RunDestination, inputs: LaunchInputs,
        build?: ArtefactRef, action?: BuildAction,
    ): Promise<LaunchRequest | undefined> {
        const { role, entry } = inputs;
        const grant = await reviewGrant(target.workspace, "run", target.graphFingerprint, "Run the selected Sarga target?",
            [`${destination.id} · ${destination.platform}`, role.trim(), entry, build?.identity].filter(Boolean).join("\n"));
        if (!grant) return undefined;
        return {
            target, build, destinationId: destination.id, variant: build?.launch?.variant ?? action?.variant ?? target.target,
            entry, arguments: [], roles: [role], debug: false, grant,
        };
    }

    private async selectLaunchValue(values: readonly string[], title: string): Promise<string | undefined> {
        return values.length === 1 ? values[0] : vscode.window.showQuickPick(values, { title });
    }

    private async destination(
        target: TargetRef, build?: ArtefactRef, managedOnly = false, inputs?: LaunchInputs,
    ): Promise<RunDestination | undefined> {
        const offered = await this.requests.read<readonly RunDestination[]>(
            "sarga/run/destinationOptions", { target, build, role: inputs?.role, entry: inputs?.entry });
        const choices = managedOnly ? offered.filter(destination =>
            destination.launchFormats.length > 0 && (!build || destination.id !== "local-desktop"),
        ) : offered;
        if (!choices.length) throw new Error("The installed SDK has no run destinations for this target.");
        const packagedDesktop = !build && !managedOnly ? choices.find(destination => destination.id === "desktop-packaged") : undefined;
        const ordered = packagedDesktop ? [packagedDesktop, ...choices.filter(destination => destination !== packagedDesktop)] : choices;
        const selected = (await vscode.window.showQuickPick(ordered.map(destination => ({
            label: destination.id, description: `${destination.platform} · ${destination.kind}`,
            detail: [destination.architecture, destination.version, ...destination.prerequisites.map(item => item.message)].join(" · "),
            destination,
        })), { title: "Sarga run destination" }))?.destination;
        const errors = selected?.prerequisites.filter(item => item.severity === "error") ?? [];
        if (errors.length) throw new Error(errors.map(item => item.message).join("\n"));
        return selected;
    }

    activeRuns(target: TargetRef): readonly RunRef[] {
        return [...this.running.values()].flatMap(session => session.roles).filter(role => {
            const owner = role.build.target;
            return !!owner && sameTreeTarget(owner, target);
        });
    }

    private observe(update: OperationProgress<RunSession>): void {
        if (update.snapshot) {
            this.runningOperations.set(update.operationId, update.snapshot.id);
            this.record(update.snapshot);
        }
        if (update.phase !== OperationPhase.Queued && update.phase !== OperationPhase.Running) {
            const session = this.runningOperations.get(update.operationId);
            this.runningOperations.delete(update.operationId);
            if (session) this.updateRunning(session);
        }
        this.receipts(update.outputs);
    }

    private record(session: RunSession): void {
        this.updateRunning(session.id, session);
        for (const role of session.roles) this.observed.set(this.runKey(role), role);
        this.receipts(session.logs);
        if (session.installReceiptId && !this.installs.has(session.installReceiptId)) {
            this.installs.add(session.installReceiptId);
            const install = session.installation;
            const evidence = [session.installReceiptId, install?.applicationId, install?.nativeDeviceId, install?.destinationId];
            this.output.info(`Install receipt · ${evidence.filter(Boolean).join(" · ")}`);
        }
        if (session.nativeState) this.output.info(`Runtime state · ${session.nativeState}`);
        if (session.readiness) this.output.info(`Runtime readiness · ${session.readiness}`);
        for (const uri of session.liveLogs) this.output.info(uri);
    }

    private updateRunning(id: string, session?: RunSession): void {
        const previous = this.running.get(id);
        const next = session?.phase === OperationPhase.Running && session.roles.length ? session : undefined;
        if (!previous && !next) return;
        if (next) this.running.set(id, next);
        else this.running.delete(id);
        const changed = [...(previous?.roles ?? []), ...(next?.roles ?? [])].map(role => role.build.target);
        const owners = new Map(changed.flatMap(target => target
            ? [[JSON.stringify([target.workspace.root, target.module, target.target]), target] as const] : []));
        for (const target of owners.values()) this.onRunsChanged(target);
    }

    private runKey(run: RunRef): string {
        return `${run.id}\0${run.role}`;
    }

    private async pickRun(): Promise<RunRef | undefined> {
        const runs = [...this.observed.values()];
        if (!runs.length) throw new Error("Choose a Sarga process from a recorded run.");
        return (await vscode.window.showQuickPick(runs.map(run => ({
            label: runLabel(run), description: runLocation(run), detail: run.entryId ?? run.id, run,
        })), { title: "Exact Sarga run" }))?.run;
    }

    private receipts(receipts: readonly ArtefactRef[]): void {
        for (const result of receipts) this.output.info(`${result.format} · ${result.uri} · ${result.identity}`);
    }
}

function nativeBuildDestination(destination: RunDestination): boolean {
    return destination.id !== "local" && destination.id !== "local-desktop";
}

function runLabel(run: RunRef): string {
    return `${run.nativeBinding?.roleId ?? run.role} · process ${run.processId}`;
}

function runLocation(run: RunRef): string {
    const native = run.nativeBinding;
    return [native?.destinationId ?? run.destinationId, native?.worldId].filter(Boolean).join(" · ");
}


// Matches the shared BuildRequest approval identity for already selected receipt pins.
function buildFingerprint(action: BuildAction, inputs: Readonly<Record<string, ArtefactRef>>): string {
    const slots = Object.keys(inputs).sort();
    if (slots.length === 0) return action.selectionFingerprint;
    const digest = createHash("sha256").update(action.selectionFingerprint);
    for (const slot of slots) {
        const receipt = inputs[slot];
        for (const field of [slot, receipt.receiptId ?? "", receipt.identity]) {
            digest.update(`${Buffer.byteLength(field, "utf8")}:`).update(field, "utf8");
        }
    }
    return digest.digest("hex");
}
