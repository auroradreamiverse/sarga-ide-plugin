import type { PipelineGraph, PipelineRun, SharedRunGraph } from "./CreativeProtocol";
import { escapeHtml } from "./ReadOnlyViews";
import { OperationPhase, type ArtefactRef, type BuildOutput, type Diagnostic, type OperationProgress } from "./SargaProtocol";

const phaseLabels = ["Queued", "Running", "Reused", "Skipped", "Failed", "Cancelled", "Completed"];
const savedActions = [
    "results.open", "results.preview", "results.open-blender", "results.open-unreal", "run.saved-build", "results.delivery",
    "asset.import", "asset.reimport", "results.delivery-status",
] as const;
export type SavedAction = typeof savedActions[number];
export function isRunProgressAction(event: string): boolean {
    return event === "logs" || event === "details" || event === "results" || /^(result|result-menu):/u.test(event) ||
        event === "result-menu-close" || /^(step|result-action):\d+$/u.test(event);
}

export type BuildResultAction = { readonly id: SavedAction; readonly title: string; readonly problem?: string };
export type BuildResultActions = (ref: ArtefactRef, action?: SavedAction) => Promise<readonly BuildResultAction[]>;

type Stage = {
    readonly id: string;
    readonly phase: OperationPhase;
    readonly percent?: number;
    readonly outputs: Map<string, ArtefactRef>;
    readonly diagnostics: Map<string, Diagnostic>;
    readonly status: string[];
    readonly elapsed?: string;
    readonly reportedState?: string;
};

export class VsCodeRunProgress {
    private readonly stages = new Map<string, Stage>();
    private outputs: readonly ArtefactRef[] = [];
    private primary?: string;
    private active?: string;
    private sequence = -1;
    private operation?: string;
    private invocation?: string;
    private completed = false;
    private generation = 0;
    private resultIssue = "";
    private showResultMenu = false;
    private selected?: string;
    private actions: readonly BuildResultAction[] = [];
    private graph?: PipelineGraph;
    private showLogs = false;
    private observingShared = false;

    constructor(private readonly resultActions?: BuildResultActions, private readonly action = "Build",
        private readonly stageContext?: (stage: string) => object | undefined) {}

    reset(): void {
        this.stages.clear();
        this.outputs = [];
        this.primary = undefined;
        this.active = undefined;
        this.sequence = -1;
        this.operation = undefined;
        this.invocation = undefined;
        this.completed = false;
        this.generation++;
        this.resultIssue = "";
        this.showResultMenu = false;
        this.selected = undefined;
        this.actions = [];
        this.graph = undefined;
        this.showLogs = false;
        this.observingShared = false;
    }

    report(event: OperationProgress<unknown>): boolean {
        if ((this.operation && this.operation !== event.operationId) || this.sequence >= event.sequence) return false;
        this.operation = event.operationId;
        this.sequence = event.sequence;
        const previous = this.stages.get(event.stage);
        const outputs = previous?.outputs ?? new Map();
        const diagnostics = previous?.diagnostics ?? new Map();
        for (const ref of event.outputs) outputs.set(key(ref), ref);
        for (const diagnostic of event.diagnostics) {
            diagnostics.set(JSON.stringify(diagnostic), diagnostic);
            if (diagnostic.log) outputs.set(key(diagnostic.log), diagnostic.log);
        }
        const status = previous?.status ?? [];
        if (event.detail) {
            status.push(event.detail);
            if (status.length > 100) status.shift();
        }
        this.stages.set(event.stage, {
            id: event.stage, phase: event.phase, percent: event.progress ?? previous?.percent, outputs, diagnostics, status,
            elapsed: event.elapsed ?? previous?.elapsed,
        });
        return true;
    }

    reportPipeline(event: OperationProgress<PipelineRun>): void {
        if (this.report(event) && event.snapshot) this.showPipeline(event.snapshot);
    }

    showPipeline(snapshot: PipelineRun): void {
        if (snapshot.graph && this.graph && this.graph.revision !== snapshot.graph.revision) return;
        this.graph = snapshot.graph ?? this.graph;
        this.invocation = snapshot.launch?.observation?.runId ?? this.invocation;
        for (const node of this.graph?.nodes ?? []) {
            const previous = this.stages.get(node.id);
            const state = pipelinePhase(snapshot.states[node.id]) ?? previous?.phase ?? OperationPhase.Queued;
            const outputs = previous?.outputs ?? new Map<string, ArtefactRef>();
            for (const ref of snapshot.stageReceipts?.[node.id] ?? []) outputs.set(key(ref), ref);
            this.stages.set(node.id, {
                id: node.id, phase: state, outputs, diagnostics: previous?.diagnostics ?? new Map(),
                status: previous?.status ?? [], percent: previous?.percent, elapsed: previous?.elapsed,
            });
        }
        const all = [...Object.values(snapshot.stageReceipts ?? {}).flat(), ...snapshot.evidence];
        this.outputs = [...new Map(all.map(ref => [key(ref), ref])).values()];
    }

    showShared(snapshot: SharedRunGraph): void {
        this.observingShared = true;
        this.invocation = snapshot.runId;
        const ids = new Set(snapshot.stages.map(stage => stage.declaration.id));
        if (this.active && !ids.has(this.active)) this.active = undefined;
        for (const id of this.stages.keys()) if (!ids.has(id)) this.stages.delete(id);
        const nodes = snapshot.stages.map(({ declaration }) => ({
            id: declaration.id, label: declaration.label, inputTypes: {}, outputTypes: {},
        }));
        const dependencies = Object.fromEntries(snapshot.stages.map(({ declaration }) =>
            [declaration.id, declaration.dependencies]));
        this.graph = { revision: snapshot.runId, resolved: true, nodes, dependencies, handoffs: [], diagnostics: [] };
        for (const { declaration, update } of snapshot.stages) {
            const counts = update?.progress;
            const percent = counts?.total && counts.completed !== undefined
                ? Math.min(100, Math.round(100 * counts.completed / counts.total)) : undefined;
            this.stages.set(declaration.id, {
                id: declaration.id, phase: sharedPhase(update?.state), percent, outputs: new Map(), diagnostics: new Map(),
                status: [update?.detail,
                    counts?.completed === undefined ? undefined : [counts.completed, counts.total === undefined ? ""
                        : `of ${counts.total}`, (counts.unit ?? "")].filter(part => part !== "").join(" "),
                ].filter((line): line is string => !!line),
                elapsed: update ? `${update.elapsedMillis} ms` : undefined,
                reportedState: update?.state,
            });
        }
    }

    complete(output: BuildOutput | undefined): void {
        if (output) this.completeOutputs(output.produced, output.primary);
    }

    completeOutputs(outputs: readonly ArtefactRef[], primary?: ArtefactRef, invocation?: string): void {
        this.completed = true;
        this.invocation = invocation ?? this.invocation;
        this.outputs = [...new Map(outputs.map(ref => [key(ref), ref])).values()];
        this.primary = primary && key(primary);
        for (const ref of this.outputs) {
            const stage = ref.buildEvidence?.stageId ?? (this.stages.size === 1 ? this.stages.keys().next().value : undefined);
            if (stage) this.stages.get(stage)?.outputs.set(key(ref), ref);
        }
    }

    async select(event: string, render: () => void): Promise<void> {
        if (event === "result-menu-close") {
            this.showResultMenu = false;
            render();
            return;
        }
        if (event === "details" || event === "logs" || event === "results") {
            this.showResultMenu = false;
            this.showLogs = event === "logs";
            if (event === "results") {
                this.active = undefined;
                this.selected = undefined;
                this.actions = [];
            }
            render();
            return;
        }
        if (event.startsWith("step:")) {
            this.showResultMenu = false;
            const stage = this.graphStages()[Number(event.slice("step:".length))];
            if (stage) {
                this.active = stage.id;
                this.selected = undefined;
                this.actions = [];
                render();
            }
            return;
        }
        const refs = this.visibleOutputs();
        if (event.startsWith("result:") || event.startsWith("result-menu:")) {
            const receiptKey = event.slice(event.indexOf(":") + 1);
            this.showResultMenu = event.startsWith("result-menu:");
            const ref = refs.find(item => encodeURIComponent(key(item)) === receiptKey);
            if (!ref) return;
            const selected = key(ref);
            const generation = this.generation;
            this.selected = selected;
            this.actions = [];
            this.resultIssue = "";
            render();
            try {
                const offered = await this.resultActions?.(ref) ?? [];
                if (this.selected !== selected || this.generation !== generation) return;
                this.actions = offered.filter(action => savedActions.includes(action.id));
            } catch (failure) {
                if (this.selected !== selected || this.generation !== generation) return;
                this.resultIssue = failure instanceof Error ? failure.message : String(failure);
            }
            render();
        } else if (event.startsWith("result-action:")) {
            const ref = refs.find(ref => key(ref) === this.selected);
            const action = this.actions[Number(event.slice("result-action:".length))];
            if (ref && action && !action.problem) {
                this.showResultMenu = false;
                render();
                try {
                    await this.resultActions?.(ref, action.id);
                } catch (failure) {
                    if (this.selected === key(ref)) {
                        this.resultIssue = failure instanceof Error ? failure.message : String(failure);
                        render();
                    }
                }
            }
        }
    }

    render(): string {
        const stages = this.graphStages();
        if (!stages.length && !this.outputs.length && !this.completed) return "";
        const chosen = this.active && this.stages.get(this.active);
        const levels = graphLevels(this.graph);
        const graph = stages.map((stage, index) => {
            const reported = stage.reportedState?.toLowerCase();
            const state = reported ? reported[0].toUpperCase() + reported.slice(1) : phaseLabels[stage.phase] ?? "Reported";
            const marker = stage.phase === OperationPhase.Running ? " running" : "";
            const details = stage.percent === undefined ? state : `${state} · ${stage.percent}%`;
            const name = this.graph?.nodes.find(node => node.id === stage.id)?.label ?? stage.id.split("/").at(-1) ?? stage.id;
            const dependencies = this.graph?.dependencies[stage.id] ?? [];
            const chain = dependencies.length ? `<small class="run-dependencies">← ${escapeHtml(dependencies.join(", "))}</small>` : "";
            const placement = this.graph ? ` style="grid-column:${levels.get(stage.id) ?? 1}"` : "";
            const context = this.observingShared ? undefined : this.stageContext?.(stage.id);
            const debugReason = context && "sargaDebugReason" in context ? context.sargaDebugReason : undefined;
            const title = [stage.id, details, stage.elapsed, dependencies.length && `Depends on ${dependencies.join(", ")}`,
                typeof debugReason === "string" && debugReason].filter(Boolean).join(" · ");
            const menu = context ? ` data-vscode-context="${escapeHtml(JSON.stringify(context))}"` : "";
            return `<button${menu} data-action="step:${index}" aria-pressed="${stage === chosen}" class="run-node${marker}"${placement}
title="${escapeHtml(title)}"><strong>${escapeHtml(name)}</strong><small>${escapeHtml(details)}</small>${chain}</button>`;
        }).join("");
        const stage = chosen || stages.at(-1);
        const diagnostics = [...stage?.diagnostics.values() ?? []];
        const status = stage?.status ?? [];
        const logs = [...new Set([
            ...diagnostics.flatMap(item => [...item.logReferences ?? [], ...item.log ? [item.log.uri] : []]),
            ...this.reportedOutputs().filter(logRef).map(ref => ref.uri),
        ])];
        return `<style>
.run-graph{display:flex;align-items:center;gap:1.35rem;overflow:auto;padding:.45rem .15rem 1rem}
.run-node{position:relative;min-width:8rem;border:1px solid var(--vscode-panel-border);border-radius:.5rem;
text-align:left;background:var(--vscode-sideBar-background);color:var(--vscode-editor-foreground)}
.run-graph.has-dependencies{display:grid;grid-auto-columns:minmax(8rem,1fr);align-items:stretch}
.run-dependencies{color:var(--vscode-descriptionForeground);margin-block-start:.25rem}
.run-node[aria-pressed=true]{border-color:var(--vscode-focusBorder)}.run-node strong,.run-node small{display:block}
.run-node.running strong::before{content:"";display:inline-block;width:.55em;height:.55em;border-radius:100%;
background:var(--vscode-progressBar-background);margin-inline-end:.4rem;animation:sarga-progress 1.3s ease-in-out infinite alternate}
.run-node.running .run-dependencies{animation:sarga-progress 1.3s ease-in-out infinite alternate}
@keyframes sarga-progress{from{opacity:.35}to{opacity:1}}@media(prefers-reduced-motion:reduce){.run-node.running strong::before,.run-node.running .run-dependencies{animation:none}}
.run-step{overflow-wrap:anywhere;border-inline-start:2px solid var(--vscode-panel-border);padding-inline-start:.85rem}
.run-step ul{padding-inline-start:1.2rem}.run-step button{margin:.2rem .25rem .25rem 0}
.run-result { position:relative }
.run-result-menu { position:absolute; inset-inline-start:0; z-index:1; min-width:12rem; margin:0; padding:4px;
background:var(--vscode-menu-background); color:var(--vscode-menu-foreground); box-shadow:0 2px 6px var(--vscode-widget-shadow) }
.run-result-menu button { display:block; margin:0; width:100%; text-align:left; color:inherit; background:transparent }
.run-result-menu button:hover { color:var(--vscode-menu-selectionForeground); background:var(--vscode-menu-selectionBackground) }
.run-result-menu button:disabled { color:var(--vscode-disabledForeground) }
</style><section aria-label="${this.action} progress"><h2>Progress</h2>
<div class="run-graph${this.graph ? " has-dependencies" : ""}" role="group" aria-label="${this.action} stages">${graph}</div></section>
<section class="run-step" aria-label="Selected ${this.action.toLowerCase()} step">${chosen ? `<h3>${escapeHtml(chosen.id)}</h3>` : ""}
${this.action === "Run" ? `<nav><button data-action="details">Details</button>
<button data-action="logs" aria-pressed="${this.showLogs}">Logs</button>
<button data-action="results">Run Results</button></nav>` : ""}
${this.showLogs ? "" : list(diagnostics.map(item => `${item.code} · ${item.message}`))}
${(this.showLogs || this.action === "Build") && logs.length ? "<h3>Logs</h3>" + list(logs) : ""}
${status.length ? `<h3>SDK status</h3><pre>${escapeHtml(status.join("\n"))}</pre>` : ""}
${this.showLogs ? "" : this.renderResults()}</section>`;
    }

    private renderResults(): string {
        const refs = this.visibleOutputs();
        if (this.action !== "Run" && !refs.length) return "";
        const heading = this.action === "Run" ? "Artefacts from this run" : "Build Results";
        const invocation = this.invocation ?? this.operation;
        const chosen = refs.find(ref => key(ref) === this.selected);
        const actions = this.actions.map((action, index) =>
            `<button data-action="result-action:${index}"${action.problem ? ` disabled title="${escapeHtml(action.problem)}"` : ""}>${escapeHtml(action.title)}</button>`).join("");
        const rows = refs.map(ref => {
            const id = key(ref);
            const stages = this.graphStages().filter(stage => stage.outputs.has(id)).map(stage => stage.id);
            const producer = ref.buildEvidence?.stageId ?? stages.join(", ");
            const file = ref.uri.replace(/\/$/u, "").split("/").at(-1) ?? ref.format;
            return `<li class="run-result"><button data-action="result:${encodeURIComponent(id)}" title="${escapeHtml(ref.uri)}">
${escapeHtml([file, ref.format, ref.receiptId].filter(Boolean).join(" · "))}</button>${producer ? " · " + escapeHtml(producer) : ""}
${id === this.primary ? " · Primary" : ""}
${this.showResultMenu && id === this.selected && actions ? `<menu class="run-result-menu" aria-label="Artefact actions">${actions}</menu>` : ""}</li>`;
        });
        return `<section aria-label="${heading}"><h3>${heading}</h3>
${invocation ? `<p>Invocation · ${escapeHtml(invocation)}</p>` : ""}
${rows.length ? `<ul>${rows.join("")}</ul>` : "<p>No artefacts for this run.</p>"}
${chosen ? `<p>${escapeHtml(chosen.uri)} · ${escapeHtml(chosen.receiptId ?? chosen.identity)}</p>` : ""}
${chosen && this.resultIssue ? `<p role="status">${escapeHtml(this.resultIssue)}</p>` : ""}
${this.showResultMenu ? "" : actions}</section>`;
    }

    private graphStages(): Stage[] {
        const declared = (this.graph?.nodes ?? []).flatMap(node => {
            const stage = this.stages.get(node.id);
            return stage ? [stage] : [];
        });
        const ids = new Set(declared.map(stage => stage.id));
        return [...declared, ...[...this.stages.values()].filter(stage => !ids.has(stage.id))];
    }

    private visibleOutputs(): readonly ArtefactRef[] {
        return this.reportedOutputs().filter(ref => !logRef(ref));
    }

    private reportedOutputs(): readonly ArtefactRef[] {
        if (this.active) return [...(this.stages.get(this.active)?.outputs.values() ?? [])];
        const outputs = [...this.stages.values()].flatMap(stage => [...stage.outputs.values()]);
        return [...new Map([...this.outputs, ...outputs].map(ref => [key(ref), ref])).values()];
    }
}

function logRef(ref: ArtefactRef): boolean {
    return ref.format === "log" || ref.format === "sarga-unreal-log";
}

function key(ref: ArtefactRef): string {
    return JSON.stringify([ref.receiptId, ref.uri, ref.identity]);
}

function list(lines: readonly string[]): string {
    return lines.length ? `<ul>${lines.map(line => `<li>${escapeHtml(line)}</li>`).join("")}</ul>` : "";
}

function pipelinePhase(phase: string | number | undefined): OperationPhase | undefined {
    if (typeof phase === "number") return phase;
    const index = phaseLabels.findIndex(label => label.toLowerCase() === phase?.toLowerCase());
    return index < 0 ? undefined : index as OperationPhase;
}

function graphLevels(graph?: PipelineGraph): ReadonlyMap<string, number> {
    const levels = new Map<string, number>();
    const unresolved = new Set(graph?.nodes.map(node => node.id) ?? []);
    while (unresolved.size) {
        const available = [...unresolved].filter(stage => !graph?.dependencies[stage]?.some(input => unresolved.has(input)));
        if (!available.length) break;
        for (const stage of available) {
            const inputs = graph?.dependencies[stage] ?? [];
            levels.set(stage, 1 + Math.max(0, ...inputs.map(input => levels.get(input) ?? 0)));
            unresolved.delete(stage);
        }
    }
    return levels;
}

function sharedPhase(state: string | undefined): OperationPhase {
    switch (state?.toLowerCase()) {
        case "succeeded": return OperationPhase.Completed;
        case "blocked": return OperationPhase.Skipped;
        default: return pipelinePhase(state) ?? OperationPhase.Queued;
    }
}
