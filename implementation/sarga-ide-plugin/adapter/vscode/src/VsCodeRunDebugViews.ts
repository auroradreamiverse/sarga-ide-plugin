import type { PipelineRun, SharedRunCatalogue, SharedRunGraph, SharedRunRecord } from "./CreativeProtocol";
import { createHash, randomUUID } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type { ActionContextResult, ContextualActionCandidate, SourceSpan } from "./ActionContextProtocol";
import type { ContextualActionHandler, ContextualActionInvocation } from "./VsCodeContextualActions";
import type { BuildMeasurementSet } from "./BuildMeasurementProtocol";
import { trackRunDebugger, type RunDebuggerObserver } from "./VsCodeRunDebugger";
import { showAuthoredRunReview, type AuthoredRunOutcome, type AuthoredStageMenu, type AuthoredRunActions } from "./VsCodeAuthoredRunView";
import { buildItemLabels, type BuildItemReview, type BuildItemReviewQuery } from "./BuildHierarchyProtocol";
import { readSavedArtefacts } from "./SavedArtefacts";
import type { ArtefactView } from "./CreativeProtocol";
import { serverCommand } from "./PackagedServers";
import {
    ActionGrant, ArtefactRef, BuildAction, BuildOutput, BuildRequest, BuildRunRequest, Diagnostic,
    LaunchRequest, OperationPhase, OperationProgress, RunDestination, RunRef, RunSession, TargetRef,
} from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { VsCodeProjectActions } from "./VsCodeProjectActions";
import { ReadOnlyViews } from "./ReadOnlyViews";
import { openGameBuildView } from "./VsCodeGameBuildView";
import { showGameRunView } from "./VsCodeGameRunView";
import { cacheApproval, cacheSummary, openBuildItemReviewView } from "./VsCodeBuildItemReviewView";
import type { BuildResultActions } from "./VsCodeRunProgress";
import { diagnosticMessage } from "./WorkflowRequests";
import { sameTreeTarget } from "./VsCodeProjectTree";
import { VsCodeRuntimeInspection } from "./VsCodeRuntimeInspection";
import { matchesLaunchBuild, matchesSavedLaunch, runDestinationKey, selectRole } from "./ContextualLaunchSelection";
import type { LaunchInputs } from "./ContextualLaunchSelection";

type DebugSelection = {
    readonly run: RunRef;
    readonly expectedBuild: string;
    readonly grant: ActionGrant;
    readonly world?: string;
};

export interface PreparedEntryLaunch {
    readonly invocation: ContextualActionInvocation;
    readonly target: TargetRef;
    readonly inputs: LaunchInputs;
    readonly destination: RunDestination;
    readonly action: BuildAction;
}

const debugStartups = [
    { label: "Stop before game starts", action: "debug.launch" },
    { label: "Attach after startup", action: "debug.attach" },
] as const;

export type DebugStartup = typeof debugStartups[number]["action"];

export interface EntryLaunchPreferences {
    readonly role?: string;
    readonly destinationId?: string;
    readonly chooseDestination?: boolean;
}

type DebugSnapshot = { readonly run: RunRef };
type DebugSessionAdoption = { readonly snapshot: DebugSnapshot; readonly grant: ActionGrant };

export class VsCodeRunDebugViews {
    private readonly approvals = new Map<string, {
        target: TargetRef;
        selection: DebugSelection | DebugSessionAdoption;
        request: "launch" | "attach";
        source?: SourceSpan;
        reportDebugger?: RunDebuggerObserver;
    }>();
    private readonly observed = new Map<string, RunRef>();
    private readonly debugRuns = new Map<string, { run: RunRef; session: vscode.DebugSession }>();
    private readonly managedDebugRuns = new Map<string, RunRef>();
    private readonly running = new Map<string, RunSession>();
    private readonly runningOperations = new Map<string, string>();
    private readonly installs = new Set<string>();
    private readonly inspection: VsCodeRuntimeInspection;

    constructor(
        private readonly context: vscode.ExtensionContext,
        private readonly requests: Pick<SargaRequests, "command" | "read" | "run">,
        private readonly projects: Pick<VsCodeProjectActions, "activeTarget">,
        private readonly output: vscode.LogOutputChannel,
        private readonly views: ReadOnlyViews,
        private readonly onRunsChanged: (target: TargetRef) => void = () => {},
        private readonly buildResults?: BuildResultActions,
    ) {
        this.inspection = new VsCodeRuntimeInspection(requests, views);
    }

    bind(): vscode.Disposable[] {
        return [
            this.requests.command("sarga.debugGame", location => this.debugGame(location)),
            this.requests.command("sarga.attachRuntime", () => this.attach()),
            this.requests.command("sarga.stopRun", () => this.stop()),
            this.requests.command("sarga.rerun", () => this.rerun()),
            vscode.debug.registerDebugAdapterDescriptorFactory("sarga", {
                createDebugAdapterDescriptor: session => {
                    if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before debugging a Sarga run.");
                    const entered = this.debugApproval(session.configuration);
                    if (!entered) throw new Error("Start the debug session from a reviewed Sarga Run and Debug action.");
                    const executable = serverCommand(this.context, "debug-protocol", ["--target", JSON.stringify(entered.target)]);
                    const run = "snapshot" in entered.selection ? entered.selection.snapshot.run : entered.selection.run;
                    this.debugRuns.set(session.id, { run, session });
                    return new vscode.DebugAdapterExecutable(executable.command, executable.args);
                },
            }),
            vscode.debug.registerDebugAdapterTrackerFactory("sarga", {
                createDebugAdapterTracker: session => {
                    const approved = this.debugApproval(session.configuration);
                    if (!approved?.reportDebugger) return undefined;
                    const run = "snapshot" in approved.selection ? approved.selection.snapshot.run : approved.selection.run;
                    const publish = approved.reportDebugger;
                    return trackRunDebugger(run, session.id, state => {
                        publish(state);
                        const path = state.frame?.origin === "Authored Sarga source" ? state.frame.path : undefined;
                        if (path && state.state === "Paused") {
                            const uri = path.startsWith("file:") ? vscode.Uri.parse(path) : vscode.Uri.file(path);
                            void Promise.resolve(vscode.commands.executeCommand("revealInExplorer", uri)).catch(() => undefined);
                        }
                    });
                },
            }),
            vscode.debug.onDidTerminateDebugSession(session => { void this.debugTerminated(session); }),
        ];
    }

    contextualHandlers(openResult?: (ref: ArtefactRef) => Promise<void>): [string, ContextualActionHandler][] {
        const build = this.contextual(choice => this.buildContext(choice));
        const buildAndRun = this.contextual((choice, invocation) => this.launchContext(choice, invocation, "build"));
        const saved = this.contextual((choice, invocation) => this.launchContext(choice, invocation, "saved"));
        const debug = this.contextual((choice, invocation) => this.launchContext(choice, invocation, "debug"));
        return [
            ["build.target", build], ["build.owning-target", build], ["game.build", build],
            ["game.destination", this.contextual(choice => this.chooseDestinationContext(choice))],
            ["game.run", this.contextual((choice, invocation) => this.gameRun(choice, invocation))],
            ["source.build-run-entry", buildAndRun],
            ["source.run-declared-operation", buildAndRun],
            ["game.debug", this.contextual((choice, invocation) => this.gameRun(choice, invocation, true))], ["source.debug-entry", debug],
            ["run.saved-build", this.contextual((choice, invocation) => this.savedGameRun(choice, invocation))],
            ["source.run-saved-build", saved], ["source.run-entry", saved],
            ["run.inspect", this.contextual(choice => this.inspection.showContext(this.runFrom(choice), choice.workflow?.runtime))],
            ["run.results", this.contextual(choice => this.inspection.showResults(
                this.runFrom(choice), choice.workflow?.runResults, openResult))],
            ["run.capture", this.contextual(choice => this.inspection.captureContext(
                this.runFrom(choice), choice.workflow?.runtime, choice.workflow?.capture))],
            ["run.attach", this.contextual(choice => this.attachRun(this.runFrom(choice)))],
            ["run.detach", this.contextual(choice => this.detachRun(this.runFrom(choice)))],
            ["run.stop", this.contextual(choice => this.stopRun(this.runFrom(choice)))],
            ["run.restart", this.contextual(async choice => { await this.rerunSelected(this.runFrom(choice)); })],
            ["run.logs", this.contextual(choice => this.showLogs(choice))],
            ["operation.logs", this.contextual(choice => this.showLogs(choice))],
            ["operation.progress", this.contextual(choice => this.showOperation(choice))],
            ["operation.cancel", this.contextual(async choice => {
                const operation = choice.workflow?.active;
                if (!operation || !vscode.workspace.isTrusted) return;
                await this.requests.read<void>("sarga/operations/cancel", { id: operation.id });
            })],
        ];
    }

    private contextual(handle: (choice: ContextualActionCandidate,
        invocation: ContextualActionInvocation) => Promise<void>): ContextualActionHandler {
        return async invocation => {
            const { candidate } = invocation;
            if (!candidate) throw new Error("Select the exact Sarga execution action.");
            if (candidate.requiresGradlePreparation) throw new Error("Prepare Gradle for this action before starting it.");
            await handle(candidate, invocation);
        };
    }

    private runFrom(choice: ContextualActionCandidate): RunRef {
        const run = choice.workflow?.run;
        if (!run?.build.target || !choice.target || !sameTreeTarget(run.build.target, choice.target)) {
            throw new Error("Select the exact Sarga run and role for this action.");
        }
        return run;
    }

    private async chooseDestinationContext(choice: ContextualActionCandidate): Promise<void> {
        const { target, destination } = choice;
        if (!target || !destination) throw new Error("Select the destination reported for this Sarga target.");
        await this.context.workspaceState.update(runDestinationKey(target), destination.id);
        void vscode.window.showInformationMessage(`Selected ${destination.id} for ${target.module} · ${target.target}.`);
    }

    private async debugTerminated(session: vscode.DebugSession): Promise<void> {
        const binding = this.debugRuns.get(session.id);
        this.debugRuns.delete(session.id);
        const run = binding?.run;
        const target = run?.build.target;
        if (!run || !target) return;
        const key = this.runKey(run);
        if (this.managedDebugRuns.has(key)) {
            try {
                const state = await this.requests.read<ActionContextResult>("sarga/actions/context", {
                    workspace: target.workspace, subject: { workflow: { run } },
                });
                if (!state.actions.some(action => action.id === "run.stop" && !action.diagnostic &&
                    action.candidates.some(choice => !choice.diagnostic))) {
                    this.managedDebugRuns.delete(key);
                }
            } catch (error) {
                this.output.error(error instanceof Error ? error.message : String(error));
            }
        }
        this.onRunsChanged(target);
    }

    private async gameRun(choice: ContextualActionCandidate, invocation: ContextualActionInvocation, debug = false): Promise<void> {
        const target = choice.target;
        if (!target) throw new Error("Select the target that owns this Sarga game.");
        const inputs = await this.launchInputs(undefined, choice.buildAction, choice);
        if (!inputs) return;
        return showGameRunView(this.views, {
            label: `${target.module} · ${target.target}`, inputs, configured: this.configuredDestination(target, choice), debug,
            destinations: () => this.requests.read("sarga/run/destinationOptions", {
                target, role: inputs.role, entry: inputs.entry, build: undefined,
            }),
            builds: async destination => (await this.buildCatalogue(target, destination))
                .filter(action => {
                    const engine = choice.buildAction?.native?.engine;
                    return matchesLaunchBuild(action, destination, inputs) && (!engine || action.native?.engine === engine);
                }),
            start: (destination, action, args, observe, reportDebugger) => {
                if (!action) throw new Error("Review a destination-bound build for this entry.");
                return this.launchEntry({ invocation: { ...invocation, reportDebugger }, target, inputs, destination, action },
                    debug, args, undefined, observe);
            },
            ...this.gameRunControls(),
        }, this.buildResults);
    }

    private async savedGameRun(choice: ContextualActionCandidate, invocation: ContextualActionInvocation): Promise<void> {
        const target = choice.target;
        const saved = choice.evidence?.ref;
        if (!target) throw new Error("Select the target that owns this Sarga build.");
        if (!saved) return this.launchSaved(target, invocation);
        await this.requireSavedGameBuild(target, choice, saved);
        const inputs = await this.launchInputs(saved, undefined, choice);
        if (!inputs) return;
        return showGameRunView(this.views, {
            label: choice.label, inputs, variant: saved.launch?.variant, saved,
            configured: this.configuredDestination(target, choice),
            destinations: () => this.requests.read("sarga/run/destinationOptions", {
                target, role: inputs.role, entry: inputs.entry, build: saved,
            }),
            builds: async () => [],
            debugSaved: async (destination, args, observe, reportDebugger) => {
                await this.requireSavedGameBuild(target, choice, saved);
                const launch = await this.launchRequest(target, destination, inputs, saved, undefined, args);
                if (!launch) return;
                await this.requireCurrentSource(invocation);
                const grant = await reviewGrant(target.workspace, "debug.launch", target.graphFingerprint,
                    "Debug the exact saved build?", `${saved.identity} · ${destination.id} · ${inputs.role}`);
                if (!grant) return;
                const snapshot = await this.requests.run<DebugSnapshot>("sarga/debug/launchSaved", { launch, grant },
                    "Debugging saved Sarga build", update => observe({ ...update, snapshot: undefined }));
                await this.adoptStopped(snapshot, target, grant, undefined, reportDebugger);
            },
            start: async (destination, _, args, observe) => {
                await this.requireSavedGameBuild(target, choice, saved);
                const selection = await this.launchRequest(target, destination, inputs, saved, undefined, args);
                if (!selection) return undefined;
                await this.requireCurrentSource(invocation);
                const session = await this.requests.run<RunSession>("sarga/run/existing", selection,
                    "Running saved Sarga build", update => { this.observe(update); observe(update); });
                this.record(session);
                return session;
            },
            ...this.gameRunControls(),
        }, this.buildResults);
    }

    private configuredDestination(target: TargetRef, choice: ContextualActionCandidate): string | undefined {
        return choice.destination?.id ?? this.context.workspaceState.get<string>(runDestinationKey(target));
    }

    private async requireSavedGameBuild(target: TargetRef, choice: ContextualActionCandidate, ref: ArtefactRef): Promise<void> {
        const opened = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
        const availability = opened.metadata.availability;
        if ((availability && availability !== "current") || !isDeepStrictEqual(opened.ref, ref) ||
            !matchesSavedLaunch(ref, target, choice)) {
            throw new Error("The selected saved receipt does not match the reviewed Sarga build, entry and role.");
        }
    }

    private gameRunControls() {
        return {
            cancel: async (id: string) => {
                if (vscode.workspace.isTrusted) await this.requests.read<void>("sarga/operations/cancel", { id });
            },
            stop: (run: RunRef) => this.stopRun(run),
            attach: (run: RunRef, report: RunDebuggerObserver) => this.attachReviewedRun(run, report),
            detach: (run: RunRef) => this.detachRun(run),
            gameplay: {
                read: this.inspection.debugCheckpoint.bind(this.inspection),
                capture: this.inspection.debugCapture.bind(this.inspection),
                open: this.inspection.openDebugCapture.bind(this.inspection),
            },
            rerun: (run: RunRef, observe: (event: OperationProgress<RunSession>) => void) => this.rerunSelected(run, observe),
        };
    }

    private async launchContext(choice: ContextualActionCandidate, invocation: ContextualActionInvocation,
        mode: "build" | "saved" | "debug"): Promise<void> {
        if (mode === "saved") {
            if (!choice.target) throw new Error("Select the target that owns this Sarga build.");
            await this.launchSaved(choice.target, invocation);
            return;
        }
        const prepared = await this.prepareEntry(invocation, mode === "debug");
        if (prepared) await this.launchEntry(prepared, mode === "debug");
    }

    async prepareEntry(invocation: ContextualActionInvocation, debug: boolean,
        preferences?: EntryLaunchPreferences): Promise<PreparedEntryLaunch | undefined> {
        const { candidate: choice } = invocation;
        const target = choice?.target;
        if (!choice || !target || choice.diagnostic || choice.requiresGradlePreparation) {
            throw new Error(choice?.diagnostic?.message ?? "Select a current Sarga entry and prepare its target.");
        }
        if (choice.role && preferences?.role && choice.role !== preferences.role) {
            throw new Error("The selected entry no longer supports the saved Sarga role.");
        }
        const inputs = await this.launchInputs(undefined, choice.buildAction, { ...choice, role: preferences?.role ?? choice.role });
        if (!inputs) return undefined;
        const destination = await this.destination(target, undefined, debug, inputs, choice, preferences);
        if (!destination) return undefined;
        const action = await this.selectContextBuild(target, destination, choice, inputs);
        return action && { invocation, target, inputs, destination, action };
    }

    async launchEntry(prepared: PreparedEntryLaunch, debug: boolean, launchArguments: readonly string[] = [],
        debugStartup?: DebugStartup, observe?: (event: OperationProgress<RunSession>) => void): Promise<RunSession | void> {
        const { invocation, target, action, inputs, destination } = prepared;
        if (launchArguments.length && !destination.acceptsArguments) {
            throw new Error("The selected SDK destination cannot accept launch arguments.");
        }
        const build = await this.reviewDeclaredBuild(target, action, inputs.role,
            nativeBuildDestination(destination) ? destination.id : undefined);
        if (!build) return;
        const launch = await this.launchRequest(target, destination, inputs, undefined, action, launchArguments);
        if (!launch) return;
        if (debug) {
            const startup = debugStartup ? debugStartups.find(item => item.action === debugStartup) : await this.pickDebugStartup();
            if (!startup) return;
            const grant = await reviewGrant(target.workspace, startup.action, target.graphFingerprint, startup.label,
                [target.target, destination.id, inputs.role, inputs.entry ?? action.id].join(" · "));
            if (!grant) return;
            await this.requireCurrentSource(invocation);
            const selection = { build, launch, debugGrant: grant };
            const source = invocation.candidate?.sourceEntry?.declaration ??
                invocation.candidate?.nativeEntryLocation ?? invocation.scope.source;
            if (startup.action === "debug.launch") {
                await this.startConfigurationStop(selection, inputs.role, source, invocation.reportDebugger, observe);
            } else {
                await this.attachAfterStartup(selection, inputs.role, source, invocation.reportDebugger, observe);
            }
            return;
        }
        await this.requireCurrentSource(invocation);
        const session = await this.requests.run<RunSession>("sarga/run/buildAndRun", { build, launch },
            "Building and running Sarga", update => { this.observe(update); observe?.(update); });
        this.record(session);
        return session;
    }

    private async requireCurrentSource(invocation: ContextualActionInvocation): Promise<void> {
        if (!invocation.scope.source) return;
        const current = await this.requests.read<ActionContextResult>("sarga/actions/context", invocation.selection);
        const action = current.actions.find(action => action.id === invocation.action.id);
        const sameSource = isDeepStrictEqual(current.scope.source, invocation.scope.source);
        if (!sameSource || !action || !action.candidates.some(choice => isDeepStrictEqual(choice, invocation.candidate))) {
            throw new Error("The authored entry or SDK action changed. Review the current Sarga action before running.");
        }
    }

    private async selectContextBuild(target: TargetRef, destination: RunDestination, choice: ContextualActionCandidate,
        inputs: LaunchInputs): Promise<BuildAction | undefined> {
        const catalogue = await this.buildCatalogue(target, destination);
        const compatible = catalogue.filter(action => matchesLaunchBuild(action, destination, inputs, choice.buildAction));
        if (!compatible.length) {
            throw new Error("The selected entry and role have no matching SDK build action for this destination. Review the current Sarga actions.");
        }
        return compatible.length === 1 ? compatible[0] : this.pickBuild(compatible);
    }

    private async showLogs(choice: ContextualActionCandidate): Promise<void> {
        const workflow = choice.workflow;
        if (!workflow) throw new Error("Select a Sarga operation or run with logs.");
        const label = workflow.run ? `${runLabel(workflow.run)} · ${runLocation(workflow.run)}` : workflow.active?.id;
        const links = [...workflow.logUris, ...workflow.artefacts.map(log => log.uri)];
        await this.views.open("Sarga logs", [label, ...new Set(links)].filter(Boolean).join("\n"));
    }

    private async showOperation(choice: ContextualActionCandidate): Promise<void> {
        const operation = choice.workflow?.active;
        if (!operation) throw new Error("Select a current Sarga operation.");
        await this.views.open("Sarga operation progress", JSON.stringify(operation, null, 2));
    }

    async buildItem(query: BuildItemReviewQuery): Promise<void> {
        const review = await this.requests.read<BuildItemReview>("sarga/build/reviewItem", query);
        const { target } = query;
        const details = [
            `${buildItemLabels[review.item.kind]} · ${review.item.selector}`,
            `Target · ${target.module} · ${target.target}`,
            `Sarga compiler · ${target.sdk} · ${target.dialect === "JAVA" ? "Java" : "Kotlin"}`,
            `Source · ${review.source.uri}`,
            `Source SHA-256 · ${review.source.contentDigest}`,
            ...review.measurements.map(binding => `${binding.query.input} · ${binding.variant} · SHA-256 ${binding.digest.digest}`),
            ...(review.item.libraryTargets ?? []).map(input => `Declared library · ${input}`),
            ...review.item.outputs.map(output => `Declared output · ${output}`),
            "Build output · Sarga plan archive",
            ...review.diagnostics.map(item => item.message),
        ].join("\n");
        openBuildItemReviewView(this.views, review, details, async (refreshScope, observe) => {
            const grant = await reviewGrant(target.workspace, "compile", cacheApproval(review.fingerprint, refreshScope),
                "Build the selected Sarga item?", details + "\n" + cacheSummary(refreshScope));
            if (!grant) return undefined;
            const request: BuildRequest = {
                target, action: "compile", variant: target.target, role: "client", platform: "jvm", architecture: "any",
                grant, itemReview: review, refreshScope,
            };
            const diagnostics = await this.requests.read<readonly Diagnostic[]>("sarga/build/validate", request);
            if (diagnostics.some(issue => issue.severity === "error")) throw new Error(diagnosticMessage(diagnostics));
            return this.executeBuild(request, false, observe);
        }, this.buildResults);
    }

    async runItem(query: BuildItemReviewQuery,
        invoke: (review: BuildItemReview, observe: (event: OperationProgress<PipelineRun>) => void) => Promise<void>,
        menu?: AuthoredStageMenu, actions?: AuthoredRunActions): Promise<void> {
        try {
            await showAuthoredRunReview(this.views, query,
            selected => this.requests.read<BuildItemReview>("sarga/run/reviewItem", selected),
            binding => this.requests.read<BuildMeasurementSet>("sarga/project/measurements", binding.query),
            (review, scope, observe) => review.publicRun
                ? this.startAuthoredRun(review, scope, observe.authored) : invoke(review, observe.pipeline),
            this.buildResults, menu,
            (review, previous, receive, token) => this.observePipelineRun(review, previous, receive, token), actions);
        } catch (failure) {
            menu?.dispose();
            throw failure;
        }
    }

    private async observePipelineRun(review: BuildItemReview, previous: SharedRunGraph | undefined,
        receive: (snapshot: SharedRunGraph) => void, token: vscode.CancellationToken): Promise<void> {
        const target = review.query.target;
        const selector = review.placement?.pipeline.selector ?? review.item.selector;
        const catalogue = await this.requests.read<SharedRunCatalogue>("sarga/pipelines/listRuns", target);
        const choices = catalogue.items.filter(item => item.target === selector);
        if (!choices.length) throw new Error("Sarga reports no live Run for this pipeline.");
        const chosen = (await vscode.window.showQuickPick(choices.map(run => ({
            label: run.target, description: run.runId, detail: run.startedAt, run,
        })), { title: "Observe Sarga Run" }, token))?.run;
        if (!chosen || token.isCancellationRequested) return;
        const carried = previous?.runId === chosen.runId && isDeepStrictEqual(previous.scope, catalogue.scope) ? previous : undefined;
        const read = (record?: SharedRunRecord) => {
            const graph = record?.graph;
            if (graph && graph.runId === chosen.runId && isDeepStrictEqual(graph.scope, catalogue.scope) &&
                !token.isCancellationRequested) receive(graph);
        };
        const result = await this.requests.run<SharedRunRecord>("sarga/pipelines/observeRun", {
            target, scope: catalogue.scope, runId: chosen.runId, afterSequence: carried?.lastSequence ?? 0, previousGraph: carried,
        }, "Observe Sarga Run", update => read(update.snapshot), token);
        read(result);
    }

    private async startAuthoredRun(review: BuildItemReview, refreshScope: string | undefined,
        observe: (event: OperationProgress<AuthoredRunOutcome>) => void): Promise<AuthoredRunOutcome | undefined> {
        const { target } = review.query;
        const detail = `${review.item.selector}\n${review.source.uri}\n${cacheSummary(refreshScope)}`;
        const grant = await reviewGrant(target.workspace, "run.authored", cacheApproval(review.fingerprint, refreshScope),
            "Run the selected Sarga item?", detail);
        if (!grant) return undefined;
        return this.requests.run<AuthoredRunOutcome>("sarga/run/authored", { review, grant, refreshScope },
            "Running the selected Sarga item", observe);
    }

    async gameBuild(target: TargetRef, label: string, entry?: string): Promise<void> {
        const catalogue = async () => (await this.buildCatalogue(target))
            .filter(action => !entry || action.native?.entryIds.includes(entry));
        openGameBuildView(this.views, label, await catalogue(), catalogue, async (action, observe) => {
            const role = action.roles[0];
            if (!role) throw new Error("The selected build has no SDK role.");
            const request = await this.reviewDeclaredBuild(target, action, role);
            if (!request) return undefined;
            const diagnostics = await this.requests.read<readonly Diagnostic[]>("sarga/build/validate", request);
            if (diagnostics.some(issue => issue.severity === "error")) throw new Error(diagnosticMessage(diagnostics));
            return this.executeBuild(request, false, observe);
        }, this.buildResults);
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

    private async executeBuild(request: BuildRequest, showOutput = true,
        observe?: (event: OperationProgress<BuildOutput>) => void): Promise<BuildOutput> {
        if (showOutput) this.output.show(true);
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
            update => {
                publish(update.outputs);
                observe?.(update);
            });
        publish(result.produced);
        this.output.info(`Build ${result.reused ? "reused" : "completed"} · ${request.role} · ${request.action}`);
        return result;
    }

    private async chooseBuild(target: TargetRef, destination?: RunDestination): Promise<BuildRequest | undefined> {
        const destinationId = destination && nativeBuildDestination(destination) ? destination.id : undefined;
        const native = await this.buildCatalogue(target, destination);
        if (destination && !native.length) throw new Error("The selected target has no SDK build action for this launch format.");
        if (!native.length) return this.buildRequest(target);
        const options: Array<vscode.QuickPickItem & { action?: BuildAction }> = native.map(buildOption);
        if (!destination) options.push({ label: "SDK compile command or Gradle task" });
        const chosen = await vscode.window.showQuickPick(options, { title: "Sarga build action" });
        if (!chosen) return undefined;
        const action = chosen.action;
        if (!action) return this.buildRequest(target);
        if (!action.roles.length) throw new Error("The SDK did not return a role for this build.");
        const role = await this.selectLaunchValue(action.roles, "Sarga build role");
        if (!role) return undefined;
        return this.reviewDeclaredBuild(target, action, role, destinationId);
    }

    private async buildCatalogue(target: TargetRef, destination?: RunDestination): Promise<readonly BuildAction[]> {
        const destinationId = destination && nativeBuildDestination(destination) ? destination.id : undefined;
        const catalogue = destinationId
            ? await this.requests.read<readonly BuildAction[]>("sarga/build/destinationActions", { target, destinationId })
            : await this.requests.read<readonly BuildAction[]>("sarga/build/actions", target);
        return destination && !destinationId
            ? catalogue.filter(action => action.id === "plan-archive" && destination.launchFormats.includes("sarga-plan-archive"))
            : catalogue;
    }

    private async pickBuild(actions: readonly BuildAction[]): Promise<BuildAction | undefined> {
        return (await vscode.window.showQuickPick(actions.map(buildOption), { title: "Sarga build action" }))?.action;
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
            `${role} · ${action.toolchain} · ${action.stages.join(" → ")}`, destinationId, action.inputRevision,
            cacheSummary(), "Cold is unavailable for SDK-managed builds.",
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

    private async debugGame(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const mode = await this.pickDebugStartup();
        if (!mode) return;
        if (mode?.action === "debug.launch") {
            await this.buildForDebug(target);
            return;
        }
        const destination = await this.destination(target, undefined, true);
        if (!destination) return;
        const build = nativeBuildDestination(destination) || destination.launchFormats.length
            ? await this.chooseBuild(target, destination)
            : await this.buildRequest(target, destination);
        if (!build) return;
        const inputs = await this.launchInputs(undefined, build.declaredAction, build.declaredAction && {
            label: build.declaredAction.id, role: build.role, requiresGradlePreparation: false,
        });
        if (!inputs) return;
        const launch = await this.launchRequest(target, destination, inputs, undefined, build.declaredAction);
        if (!launch) return;
        const role = launch.roles[0];
        if (!role) return;
        const debugGrant = await reviewGrant(target.workspace, "debug.attach", target.graphFingerprint,
            "Attach after startup", `${target.target} · ${destination.id} · ${role}`);
        if (debugGrant) await this.attachAfterStartup({ build, launch, debugGrant }, role);
    }

    pickDebugStartup() {
        return vscode.window.showQuickPick(debugStartups, { title: "Sarga debugger startup" });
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
        if (debugGrant) await this.startConfigurationStop({ build, launch, debugGrant }, inputs.role);
    }

    private async startConfigurationStop(request: BuildRunRequest, role: string,
        source?: SourceSpan, report?: RunDebuggerObserver,
        observe?: (event: OperationProgress<RunSession>) => void): Promise<void> {
        if (!request.debugGrant) throw new Error("Approve the configuration-stop debugger before launching it.");
        const stopped = await this.requests.run<DebugSnapshot>("sarga/debug/launch", { request, role }, "Starting Sarga debugger",
            update => observe?.({ ...update, snapshot: undefined }));
        await this.adoptStopped(stopped, request.launch.target, request.debugGrant, source, report);
    }

    private async adoptStopped(stopped: DebugSnapshot, target: TargetRef, grant: ActionGrant,
        source?: SourceSpan, report?: RunDebuggerObserver): Promise<void> {
        const key = this.runKey(stopped.run);
        this.observed.set(key, stopped.run);
        this.managedDebugRuns.set(key, stopped.run);
        this.onRunsChanged(target);
        try {
            await this.startDebugger(target, { snapshot: stopped, grant },
                "launch", `Sarga · ${target.target} · ${stopped.run.role}`, source, report);
        } catch (error) {
            try {
                await this.requests.read<void>("sarga/run/stop", stopped.run);
            } finally {
                this.observed.delete(key);
                this.managedDebugRuns.delete(key);
                this.onRunsChanged(target);
            }
            throw error;
        }
    }

    private async attachAfterStartup(request: BuildRunRequest & { debugGrant: ActionGrant }, role: string,
        source?: SourceSpan, report?: RunDebuggerObserver,
        observe?: (event: OperationProgress<RunSession>) => void): Promise<void> {
        const run = await this.startRunForDebugger(request, role, observe);
        try {
            await this.debug(run, request.launch.target, request.debugGrant, source, report);
        } catch (error) {
            try {
                await this.stopRun(run);
            } catch (stopError) {
                this.output.error(stopError instanceof Error ? stopError.message : String(stopError));
            }
            throw error;
        }
    }

    private startRunForDebugger(request: BuildRunRequest, role: string,
        observe?: (event: OperationProgress<RunSession>) => void): Promise<RunRef> {
        return new Promise((ready, failed) => {
            let handedOff = false;
            const run = this.requests.run<RunSession>("sarga/run/buildAndRun", request, "Starting Sarga game for debugging",
                update => {
                    this.observe(update);
                    observe?.(update);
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

    private async launchSaved(target: TargetRef, invocation?: ContextualActionInvocation): Promise<void> {
        const choice = invocation?.candidate;
        const retained = choice?.evidence?.ref;
        let selected: ArtefactRef | undefined;
        if (retained) {
            const opened = await this.requests.read<ArtefactView>("sarga/artefacts/open", retained);
            if (!isDeepStrictEqual(opened.ref, retained) || !matchesSavedLaunch(retained, target, choice)) {
                throw new Error("The selected saved receipt does not match the reviewed Sarga build, entry and role.");
            }
            selected = retained;
        } else {
            const receipts = await readSavedArtefacts(this.requests, target);
            const builds = receipts.filter(({ ref, metadata }) =>
                (!metadata.availability || metadata.availability === "current") && matchesSavedLaunch(ref, target, choice));
            if (!builds.length) throw new Error("Build a launchable Sarga archive for the selected entry and role first.");
            selected = (await vscode.window.showQuickPick(builds.map(({ ref }) => ({
                label: ref.format, description: ref.uri, detail: ref.identity, ref,
            })), { title: "Exact saved build" }))?.ref;
        }
        if (!selected) return;
        const inputs = await this.launchInputs(selected, undefined, choice);
        if (!inputs) return;
        const destination = await this.destination(target, selected, false, inputs, choice);
        if (!destination) return;
        const request = await this.launchRequest(target, destination, inputs, selected);
        if (!request) return;
        if (invocation) await this.requireCurrentSource(invocation);
        const session = await this.requests.run<RunSession>("sarga/run/existing", request, "Running saved Sarga build",
            update => this.observe(update));
        this.record(session);
    }

    private async attach(): Promise<void> {
        const run = await this.pickRun();
        if (run) await this.attachRun(run);
    }

    private async attachReviewedRun(run: RunRef, report: RunDebuggerObserver): Promise<void> {
        const target = run.build.target;
        if (!target) throw new Error("Select the running Sarga role.");
        const context = await this.requests.read<ActionContextResult>("sarga/actions/context", {
            workspace: target.workspace, subject: { workflow: { run } },
        });
        const action = context.actions.find(item => item.id === "run.attach");
        const selected = action?.candidates.find(candidate => isDeepStrictEqual(candidate.workflow?.run, run));
        const diagnostic = action?.diagnostic ?? selected?.diagnostic;
        if (!selected || diagnostic) throw new Error(diagnostic?.message ?? "Sarga did not admit attaching to this running role.");
        await this.attachRun(run, report);
    }

    private async attachRun(run: RunRef, report?: RunDebuggerObserver): Promise<void> {
        const target = run.build.target;
        if (!target) throw new Error("Select a Sarga run with a current target.");
        const grant = await reviewGrant(target.workspace, "debug.attach", target.graphFingerprint,
            "Attach to this Sarga process?", `${runLabel(run)} · ${runLocation(run)}`);
        if (grant) await this.debug(run, target, grant, undefined, report);
    }

    async detachRun(run: RunRef): Promise<void> {
        if (!vscode.workspace.isTrusted) return;
        const local = [...this.debugRuns.values()].find(binding => isDeepStrictEqual(binding.run, run));
        if (local) {
            await local.session.customRequest("disconnect", { terminateDebuggee: false });
        } else {
            await this.requests.read<void>("sarga/debug/detach", run);
        }
    }

    private async stop(): Promise<void> {
        const run = await this.pickRun();
        if (run) await this.stopRun(run);
    }

    async stopRun(run: RunRef): Promise<void> {
        if (!vscode.workspace.isTrusted) return;
        await this.requests.read("sarga/run/stop", run);
        const session = this.running.get(run.id);
        if (session) this.updateRunning(session.id, { ...session, roles: session.roles.filter(role => role.role !== run.role) });
        for (const [id, binding] of this.debugRuns) {
            if (isDeepStrictEqual(binding.run, run)) this.debugRuns.delete(id);
        }
        this.managedDebugRuns.delete(this.runKey(run));
        if (run.build.target) this.onRunsChanged(run.build.target);
    }

    private async rerun(): Promise<void> {
        const run = await this.pickRun();
        if (run) await this.rerunSelected(run);
    }

    private async rerunSelected(run: RunRef, observe?: (event: OperationProgress<RunSession>) => void): Promise<RunSession | undefined> {
        const target = run.build.target;
        if (!target) throw new Error("Select a Sarga run with a current target.");
        const grant = await reviewGrant(target.workspace, "run", target.graphFingerprint,
            "Rerun the recorded Sarga build?", `${run.build.identity} · ${runLabel(run)} · ${runLocation(run)}`);
        if (!grant) return;
        const session = await this.requests.run<RunSession>("sarga/run/rerun", { selection: run, grant }, "Rerunning Sarga",
            update => { this.observe(update); observe?.(update); });
        this.record(session);
        return session;
    }

    private async debug(run: RunRef, target: TargetRef, grant: ActionGrant,
        source?: SourceSpan, report?: RunDebuggerObserver): Promise<void> {
        const selection: DebugSelection = { run, expectedBuild: run.build.identity, grant, world: run.nativeBinding?.worldId };
        await this.startDebugger(target, selection, "attach", `Sarga · ${target.target} · ${runLabel(run)}`, source, report);
    }

    private async startDebugger(
        target: TargetRef, selection: DebugSelection | DebugSessionAdoption, request: "launch" | "attach", name: string,
        source?: SourceSpan, reportDebugger?: RunDebuggerObserver,
    ): Promise<void> {
        const token = randomUUID();
        const pinned = source?.contentDigest ? source : undefined;
        this.approvals.set(token, { target, selection, request, source: pinned, reportDebugger });
        try {
            const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.parse(target.workspace.root));
            const started = await vscode.debug.startDebugging(folder, {
                type: "sarga", name, request,
                sarga: selection, sargaApproval: token, sargaSource: pinned,
            });
            if (!started) throw new Error("The Sarga debug session could not start.");
        } finally {
            this.approvals.delete(token);
        }
    }

    reviewedDebugConfiguration(configuration: vscode.DebugConfiguration): vscode.DebugConfiguration | undefined {
        const approval = this.debugApproval(configuration);
        if (!approval) return undefined;
        return {
            type: "sarga", request: approval.request, name: configuration.name,
            sarga: approval.selection, sargaApproval: configuration.sargaApproval, sargaSource: approval.source,
        };
    }

    private debugApproval(configuration: vscode.DebugConfiguration) {
        const key: unknown = configuration.sargaApproval;
        const approval = typeof key === "string" ? this.approvals.get(key) : undefined;
        if (!approval || approval.request !== configuration.request ||
            JSON.stringify(approval.selection) !== JSON.stringify(configuration.sarga)) return undefined;
        return approval;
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

    private async launchInputs(build?: ArtefactRef, action?: BuildAction,
        choice?: ContextualActionCandidate): Promise<LaunchInputs | undefined> {
        const roles = build?.launch?.roles ?? action?.roles;
        const pinnedRole = choice && selectRole(choice, roles);
        const role = pinnedRole ?? (roles ? await this.selectLaunchValue(roles, "Runtime role")
            : await vscode.window.showInputBox({ title: "Runtime role", value: "client" }));
        if (!role?.trim()) return undefined;
        const entries = build?.launch?.entries ?? action?.native?.entryIds;
        if (choice?.entryId && entries && !entries.includes(choice.entryId)) {
            throw new Error("The SDK build does not declare the selected Sarga entry.");
        }
        const entry = choice?.entryId ?? (entries ? await this.selectLaunchValue(entries, "Launch entry")
            : action ? await vscode.window.showInputBox({
                title: "Launch entry", prompt: "Leave empty to use the archive's single entry.",
            }) : "");
        return entry === undefined ? undefined : { role: role.trim(), entry: entry.trim() || undefined };
    }

    private async launchRequest(
        target: TargetRef, destination: RunDestination, inputs: LaunchInputs,
        build?: ArtefactRef, action?: BuildAction, launchArguments: readonly string[] = [],
    ): Promise<LaunchRequest | undefined> {
        const { role, entry } = inputs;
        const grant = await reviewGrant(target.workspace, "run", target.graphFingerprint, "Run the selected Sarga target?",
            [`${destination.id} · ${destination.platform}`, role.trim(), entry, build?.identity,
                launchArguments.length && `Arguments · ${JSON.stringify(launchArguments)}`].filter(Boolean).join("\n"));
        if (!grant) return undefined;
        return {
            target, build, destinationId: destination.id, variant: build?.launch?.variant ?? action?.variant ?? target.target,
            entry, arguments: launchArguments, roles: [role], debug: false, grant,
        };
    }

    private async selectLaunchValue(values: readonly string[], title: string): Promise<string | undefined> {
        return values.length === 1 ? values[0] : vscode.window.showQuickPick(values, { title });
    }

    private async destination(
        target: TargetRef, build?: ArtefactRef, managedOnly = false, inputs?: LaunchInputs,
        choice?: ContextualActionCandidate, preferences?: EntryLaunchPreferences,
    ): Promise<RunDestination | undefined> {
        const offered = await this.requests.read<readonly RunDestination[]>(
            "sarga/run/destinationOptions", { target, build, role: inputs?.role, entry: inputs?.entry });
        const choices = managedOnly ? offered.filter(destination =>
            destination.launchFormats.length > 0 && (!build || destination.id !== "local-desktop"),
        ) : offered;
        if (!choices.length) throw new Error("The installed SDK has no run destinations for this target.");
        const configured = preferences?.destinationId ?? choice?.destination?.id ??
            this.context.workspaceState.get<string>(runDestinationKey(target));
        const exact = choices.find(destination => destination.id === configured);
        if (configured && !exact && !preferences?.chooseDestination) {
            throw new Error(`The SDK does not offer ${configured} for this entry and role. Choose a compatible destination.`);
        }
        const preferred = exact ?? (!build ? choices.find(destination => destination.id === "desktop-packaged" &&
            !destination.prerequisites.some(problem => problem.severity === "error")) : undefined);
        const ordered = preferred ? [preferred, ...choices.filter(destination => destination !== preferred)] : choices;
        const selected = (preferences?.chooseDestination ? undefined : exact) ??
            (await vscode.window.showQuickPick(ordered.map(destination => ({
            label: destination.id, description: `${destination.platform} · ${destination.kind}`,
            detail: [destination.architecture, destination.version, ...destination.prerequisites.map(item => item.message)].join(" · "),
            destination,
        })), { title: "Sarga run destination" }))?.destination;
        const errors = selected?.prerequisites.filter(item => item.severity === "error") ?? [];
        if (errors.length) throw new Error(errors.map(item => item.message).join("\n"));
        return selected;
    }

    activeRuns(target: TargetRef): readonly RunRef[] {
        const roles = [...this.running.values()].flatMap(session => session.roles);
        const reported = new Map(this.managedDebugRuns);
        for (const { run } of this.debugRuns.values()) reported.set(this.runKey(run), run);
        for (const role of roles) reported.set(this.runKey(role), role);
        return [...reported.values()].filter(role => {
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
        if (update.stage === "build-output") {
            this.output.info(update.phase === OperationPhase.Reused ? "Build reused" : "Build completed");
        }
        this.receipts(update.outputs);
    }

    private record(session: RunSession): void {
        this.updateRunning(session.id, session);
        for (const role of session.roles) {
            const key = this.runKey(role);
            if (!this.observed.has(key)) this.output.info(`Process started · ${runLabel(role)} · ${runLocation(role)}`);
            this.observed.set(key, role);
        }
        this.receipts(session.logs);
        if (session.installReceiptId && !this.installs.has(session.installReceiptId)) {
            this.installs.add(session.installReceiptId);
            const install = session.installation;
            const evidence = [session.installReceiptId, install?.applicationId, install?.nativeDeviceId, install?.destinationId];
            this.output.info(`Install receipt · ${evidence.filter(Boolean).join(" · ")}`);
        }
        if (session.nativeState) this.output.info(`Runtime state · ${session.nativeState}`);
        if (session.readiness) this.output.info(`Runtime readiness · ${session.readiness}`);
        const roles = session.roles.map(runLabel).join(", ");
        for (const uri of session.liveLogs) this.output.info([roles, uri].filter(Boolean).join(" · "));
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

function buildOption(action: BuildAction): vscode.QuickPickItem & { action: BuildAction } {
    const launchable = action.id === "plan-archive" || !!action.native?.entryIds.length;
    const type = launchable ? "Launchable build" : action.stages.length === 1 && action.stages[0] === "compile" ? "Compile only" : "Build output";
    return {
        label: action.id,
        description: [type, action.variant, action.platform, action.architecture, action.profile].join(" · "),
        detail: `${action.roles.join(", ")} · ${action.toolchain} · ${action.stages.join(" → ")}`,
        action,
    };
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
