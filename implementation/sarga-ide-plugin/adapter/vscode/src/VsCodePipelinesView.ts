import { randomUUID } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type { PipelineSelection } from "./ActionContextProtocol";
import type { PipelineRun, SharedRunCatalogue, SharedRunGraph, SharedRunRecord } from "./CreativeProtocol";
import { pipelineDocument } from "./PipelineViewDocument";
import { ReadOnlyViews } from "./ReadOnlyViews";
import { reviewGrant, SargaRequests } from "./SargaRequests";

type PipelineState = {
    readonly key: string;
    readonly selection: PipelineSelection;
    readonly authored: string;
    running?: vscode.CancellationTokenSource;
    observer?: vscode.CancellationTokenSource;
    observation?: SharedRunGraph;
    outcome?: PipelineRun["outcome"];
    runStatus?: string;
    observerStatus?: string;
};

export class VsCodePipelinesView implements vscode.Disposable {
    private readonly panels = new Map<string, WorkspacePipelines>();

    constructor(private readonly requests: Pick<SargaRequests, "read" | "run">, private readonly views: ReadOnlyViews) {}

    async open(selection: PipelineSelection, authored: string, run: boolean): Promise<void> {
        const root = selection.target.workspace.root;
        let panel = this.panels.get(root);
        if (!panel) {
            panel = new WorkspacePipelines(this.requests, this.views);
            this.panels.set(root, panel);
        }
        const state = panel.show(selection, authored);
        if (run) await panel.run(state);
    }

    dispose(): void {
        for (const panel of this.panels.values()) panel.dispose();
    }
}

class WorkspacePipelines {
    private mounted?: { readonly view: vscode.WebviewPanel; readonly nonce: string };
    private readonly selections = new Map<string, PipelineState>();
    private active?: PipelineState;

    constructor(private readonly requests: Pick<SargaRequests, "read" | "run">, private readonly views: ReadOnlyViews) {}

    private mount(): vscode.WebviewPanel {
        if (this.mounted) return this.mounted.view;
        const nonce = randomUUID().replaceAll("-", "");
        const view = vscode.window.createWebviewPanel("sarga.pipelines", "Sarga Pipelines", vscode.ViewColumn.Active,
            { enableScripts: true, retainContextWhenHidden: true, localResourceRoots: [] });
        this.mounted = { view, nonce };
        const subscription = view.webview.onDidReceiveMessage(message => {
            const state = this.active;
            if (!state || this.mounted?.view !== view || message?.nonce !== nonce) return;
            void this.receive(state, message).catch(failure => {
                if (!(failure instanceof vscode.CancellationError) && this.active === state) {
                    void vscode.window.showErrorMessage(failure instanceof Error ? failure.message : String(failure));
                }
            });
        });
        view.onDidDispose(() => {
            subscription.dispose();
            if (this.mounted?.view === view) {
                this.active?.observer?.cancel();
                this.active = undefined;
                this.mounted = undefined;
            }
        });
        view.webview.html = pipelineDocument(nonce);
        return view;
    }

    show(selection: PipelineSelection, authored: string): PipelineState {
        const key = JSON.stringify([selection.target, selection.registration?.id, selection.registration?.revision, selection.pipeline.identity]);
        const state = this.selections.get(key) ?? { key, selection, authored };
        this.selections.set(key, state);
        if (this.active !== state) this.active?.observer?.cancel();
        this.active = state;
        this.mount().reveal(vscode.ViewColumn.Active);
        this.update(state);
        return state;
    }

    private async receive(state: PipelineState, message: { action?: string; index?: unknown }): Promise<void> {
        switch (message.action) {
            case "ready": return this.update(state);
            case "run": return this.run(state);
            case "attach": return this.attach(state);
            case "detach": return state.observer?.cancel();
            case "cancel": return state.running?.cancel();
            case "source": return this.views.openSource(state.selection.pipeline.uri, state.selection.pipeline.source);
            case "result": {
                const index = typeof message.index === "number" && Number.isSafeInteger(message.index) ? message.index : -1;
                const path = state.outcome?.outputPaths[index];
                if (path) return this.views.openSource(path);
                return;
            }
            case "log": {
                const log = state.outcome?.log;
                if (log) return this.views.openSource(log.uri);
            }
        }
    }

    async run(state: PipelineState): Promise<void> {
        if (state.running) return;
        const { target, pipeline, registration } = state.selection;
        if (!registration?.runnable || !isDeepStrictEqual(registration.ref, pipeline)) {
            throw new Error("Select a current runnable YAML pipeline.");
        }
        const lifetime = new vscode.CancellationTokenSource();
        state.running = lifetime;
        this.update(state);
        try {
            const grant = await reviewGrant(target.workspace, "pipeline.run", target.graphFingerprint, "Run this pipeline?", registration.id);
            if (!grant || lifetime.token.isCancellationRequested || this.active !== state) return;
            state.outcome = undefined;
            state.runStatus = "Running";
            this.update(state);
            const result = await this.requests.run<PipelineRun>("sarga/pipelines/run",
                { target, pipeline, registration, inputs: [], grant }, `Run ${registration.name}`, progress => {
                    if (state.running !== lifetime) return;
                    state.outcome = progress.snapshot?.outcome ?? state.outcome;
                    this.update(state);
                }, lifetime.token);
            state.outcome = result.outcome ?? state.outcome;
            state.runStatus = state.outcome ? `Exit ${state.outcome.exitCode}` : "Finished";
        } catch (failure) {
            state.runStatus = failure instanceof vscode.CancellationError ? "Cancelled"
                : state.outcome ? `Exit ${state.outcome.exitCode} · ${errorText(failure)}` : errorText(failure);
        } finally {
            state.running = undefined;
            lifetime.dispose();
            this.update(state);
        }
    }

    private async attach(state: PipelineState): Promise<void> {
        if (state.observer) return;
        const target = state.selection.target;
        const shelf = await this.requests.read<SharedRunCatalogue>("sarga/pipelines/listRuns", target);
        const rows = shelf.items.filter(item => item.target === state.selection.registration?.id);
        if (!rows.length) throw new Error("Sarga reports no live Run for this pipeline.");
        const selected = (await vscode.window.showQuickPick(rows.map(run => ({
            label: run.target, description: run.runId, detail: run.startedAt, run,
        })), { title: "Attach to Run" }))?.run;
        if (!selected || this.active !== state || state.observer) return;
        const previous = state.observation?.runId === selected.runId && isDeepStrictEqual(state.observation.scope, shelf.scope)
            ? state.observation : undefined;
        const lifetime = new vscode.CancellationTokenSource();
        state.observer = lifetime;
        state.observation = previous;
        state.observerStatus = "Attaching";
        this.update(state);
        try {
            const read = (record: SharedRunRecord | undefined) => {
                if (state.observer !== lifetime || lifetime.token.isCancellationRequested || record?.runId !== selected.runId ||
                    !isDeepStrictEqual(record.scope, shelf.scope)) return;
                state.observation = record.graph ?? state.observation;
                state.observerStatus = state.observation?.exit ? `Observed exit ${state.observation.exit.exitCode}` : "Attached";
                this.update(state);
            };
            const result = await this.requests.run<SharedRunRecord>("sarga/pipelines/observeRun",
                { target, scope: shelf.scope, runId: selected.runId, afterSequence: previous?.lastSequence ?? 0, previousGraph: previous },
                "Observe Sarga Run", update => read(update.snapshot), lifetime.token);
            read(result);
        } catch (failure) {
            state.observerStatus = failure instanceof vscode.CancellationError ? "Detached" : errorText(failure);
        } finally {
            state.observer = undefined;
            lifetime.dispose();
            this.update(state);
        }
    }

    private update(state: PipelineState): void {
        if (this.active !== state || !this.mounted) return;
        const { view, nonce } = this.mounted;
        void view.webview.postMessage({ nonce, key: state.key, authored: state.authored,
            name: state.selection.registration?.name, selector: state.selection.registration?.id,
            running: !!state.running, observing: !!state.observer, runStatus: state.runStatus, observerStatus: state.observerStatus,
            graph: state.observation, outcome: state.outcome });
    }

    dispose(): void {
        this.mounted?.view.dispose();
        for (const state of this.selections.values()) {
            state.observer?.cancel();
            state.running?.cancel();
        }
        this.selections.clear();
    }
}

function errorText(failure: unknown): string { return failure instanceof Error ? failure.message : String(failure); }
