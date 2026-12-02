import { randomUUID } from "node:crypto";
import * as vscode from "vscode";
import { serverCommand } from "./PackagedServers";
import {
    ActionGrant, ArtefactRef, ArtefactSummary, BuildOutput, BuildRequest, BuildRunRequest, DocumentationEntry,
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
            this.requests.command("sarga.runExample", location => this.runExample(location)),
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
        const request = target && await this.buildRequest(target);
        if (!request) return;
        const result = await this.requests.run<BuildOutput>("sarga/build/start", request, "Building Sarga target");
        this.receipts(result.produced);
        this.output.show(true);
    }

    private async buildAndRun(location: unknown, debug: boolean): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const destination = await this.destination(target);
        if (!destination) return;
        const build = await this.buildRequest(target, destination);
        if (!build) return;
        const launch = await this.launchRequest(target, destination, debug);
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

    private async runExample(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const search = await vscode.window.showInputBox({ title: "Search the SDK examples" });
        if (search === undefined) return;
        const entries = await this.requests.read<Page<DocumentationEntry>>("sarga/documentation/search", { target, search });
        const choice = await vscode.window.showQuickPick(entries.items.flatMap(entry => entry.examples.map(example => ({
            label: example.id, description: entry.title, detail: example.entry, example,
        }))), { title: "SDK example" });
        if (!choice) return;
        const { example } = choice;
        const action = await vscode.window.showQuickPick(example.entry ? ["Open Source", "Run Example"] : ["Open Source"], {
            title: example.id,
        });
        if (action === "Open Source") {
            const source = vscode.Uri.parse(example.source.uri);
            if (source.scheme !== "file") throw new Error("The SDK did not return an openable example source.");
            await vscode.window.showTextDocument(await vscode.workspace.openTextDocument(source));
        } else if (action === "Run Example" && example.entry) {
            const blocked = example.prerequisites.filter(prerequisite => prerequisite.severity === "error");
            if (blocked.length) throw new Error(blocked.map(prerequisite => prerequisite.message).join("\n"));
            await this.launchSaved(example.target, example.entry);
        }
    }

    private async launchSaved(target: TargetRef, entry?: string): Promise<void> {
        const page = await this.requests.read<Page<ArtefactSummary>>("sarga/artefacts/list", { target });
        if (page.items.length === 0) throw new Error("Build a Sarga target to obtain a saved launch receipt.");
        const chosen = await vscode.window.showQuickPick(page.items.map(({ ref }) => ({
            label: ref.format, description: ref.uri, detail: ref.identity, ref,
        })), { title: "Exact saved build" });
        if (!chosen) return;
        const destination = await this.destination(target);
        if (!destination) return;
        const request = await this.launchRequest(target, destination, false, chosen.ref, entry);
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
        target: TargetRef, destination: RunDestination, debug: boolean, build?: ArtefactRef, entry?: string,
    ): Promise<LaunchRequest | undefined> {
        const role = await vscode.window.showInputBox({ title: "Runtime role", value: "client" });
        if (!role?.trim()) return undefined;
        const grant = await reviewGrant(target.workspace, "run", target.graphFingerprint, "Run the selected Sarga target?",
            [`${destination.id} · ${destination.platform}`, role.trim(), build?.identity, entry].filter(Boolean).join("\n"));
        if (!grant) return undefined;
        return { target, build, destinationId: destination.id, variant: target.target, entry, arguments: [], roles: [role.trim()], debug, grant };
    }

    private async destination(target: TargetRef): Promise<RunDestination | undefined> {
        const choices = await this.requests.read<readonly RunDestination[]>("sarga/run/destinations", target);
        if (!choices.length) throw new Error("The installed SDK has no run destinations for this target.");
        return (await vscode.window.showQuickPick(choices.map(destination => ({
            label: destination.id, description: `${destination.platform} · ${destination.kind}`,
            detail: `${destination.architecture} · ${destination.version}`, destination,
        })), { title: "Sarga run destination" }))?.destination;
    }

    private observe(update: OperationProgress<RunSession>): void {
        if (update.snapshot) this.record(update.snapshot);
        this.receipts(update.outputs);
    }

    private record(session: RunSession): void {
        for (const role of session.roles) this.observed.set(`${role.id}\0${role.role}\0${role.processId}`, role);
        this.receipts(session.logs);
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
