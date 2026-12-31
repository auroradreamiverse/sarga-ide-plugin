import { escapeHtml } from "./ReadOnlyViews";
import { OperationPhase, type ArtefactRef, type BuildOutput, type Diagnostic, type OperationProgress } from "./SargaProtocol";

const phaseLabels = ["Queued", "Running", "Reused", "Skipped", "Failed", "Cancelled", "Completed"];
const savedActions = ["results.open", "run.saved-build", "results.delivery"] as const;
type SavedAction = typeof savedActions[number];
export type BuildResultAction = { readonly id: SavedAction; readonly title: string };
export type BuildResultActions = (ref: ArtefactRef, action?: SavedAction) => Promise<readonly BuildResultAction[]>;

type Stage = {
    readonly id: string;
    readonly phase: OperationPhase;
    readonly percent?: number;
    readonly outputs: Map<string, ArtefactRef>;
    readonly diagnostics: Map<string, Diagnostic>;
    readonly status: string[];
};

export class VsCodeRunProgress {
    private readonly stages = new Map<string, Stage>();
    private outputs: readonly ArtefactRef[] = [];
    private primary?: string;
    private active?: string;
    private sequence = -1;
    private operation?: string;
    private selected?: string;
    private actions: readonly BuildResultAction[] = [];

    constructor(private readonly resultActions?: BuildResultActions, private readonly action = "Build") {}

    reset(): void {
        this.stages.clear();
        this.outputs = [];
        this.primary = undefined;
        this.active = undefined;
        this.sequence = -1;
        this.operation = undefined;
        this.selected = undefined;
        this.actions = [];
    }

    report(event: OperationProgress<unknown>): void {
        if ((this.operation && this.operation !== event.operationId) || this.sequence >= event.sequence) return;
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
        });
    }

    complete(output: BuildOutput | undefined): void {
        this.outputs = output?.produced ?? [];
        this.primary = output?.primary && key(output.primary);
        for (const ref of this.outputs) {
            const stage = ref.buildEvidence?.stageId ?? (this.stages.size === 1 ? this.stages.keys().next().value : undefined);
            if (stage) this.stages.get(stage)?.outputs.set(key(ref), ref);
        }
    }

    async select(event: string, render: () => void): Promise<void> {
        if (event.startsWith("step:")) {
            const stage = [...this.stages.values()][Number(event.slice("step:".length))];
            if (stage) {
                this.active = stage.id;
                this.selected = undefined;
                this.actions = [];
                render();
            }
            return;
        }
        const refs = this.visibleOutputs();
        if (event.startsWith("result:")) {
            const ref = refs[Number(event.slice("result:".length))];
            if (!ref) return;
            const selected = key(ref);
            this.selected = selected;
            this.actions = [];
            render();
            const offered = await this.resultActions?.(ref) ?? [];
            if (this.selected !== selected) return;
            this.actions = offered.filter(action => savedActions.includes(action.id));
            render();
        } else if (event.startsWith("result-action:")) {
            const ref = refs.find(ref => key(ref) === this.selected);
            const action = this.actions[Number(event.slice("result-action:".length))];
            if (ref && action) await this.resultActions?.(ref, action.id);
        }
    }

    render(): string {
        const stages = [...this.stages.values()];
        if (!stages.length && !this.outputs.length) return "";
        const chosen = this.active && this.stages.get(this.active);
        const graph = stages.map((stage, index) => {
            const state = phaseLabels[stage.phase] ?? "Reported";
            const marker = stage.phase === OperationPhase.Running ? " running" : "";
            const details = stage.percent === undefined ? state : `${state} · ${stage.percent}%`;
            const name = stage.id.split("/").at(-1) || stage.id;
            return `<button data-action="step:${index}" aria-pressed="${stage === chosen}" class="run-node${marker}"
title="${escapeHtml(stage.id + " · " + details)}"><strong>${escapeHtml(name)}</strong><small>${escapeHtml(details)}</small></button>`;
        }).join("");
        const stage = chosen || stages.at(-1);
        const diagnostics = [...stage?.diagnostics.values() ?? []];
        const status = stage?.status ?? [];
        const logs = [...new Set(diagnostics.flatMap(item => [...item.logReferences ?? [], ...item.log ? [item.log.uri] : []]))];
        const refs = this.visibleOutputs();
        return `<style>
.run-graph{display:flex;align-items:center;gap:1.35rem;overflow:auto;padding:.45rem .15rem 1rem}
.run-node{position:relative;min-width:8rem;border:1px solid var(--vscode-panel-border);border-radius:.5rem;
text-align:left;background:var(--vscode-sideBar-background);color:var(--vscode-editor-foreground)}
.run-node + .run-node::before{content:"";position:absolute;left:-1.35rem;width:1.35rem;top:50%;border-top:1px solid var(--vscode-focusBorder)}
.run-node[aria-pressed=true]{border-color:var(--vscode-focusBorder)}.run-node strong,.run-node small{display:block}
.run-node.running strong::before{content:"";display:inline-block;width:.55em;height:.55em;border-radius:100%;
background:var(--vscode-progressBar-background);margin-inline-end:.4rem;animation:sarga-progress 1.3s ease-in-out infinite alternate}
@keyframes sarga-progress{from{opacity:.35}to{opacity:1}}@media(prefers-reduced-motion:reduce){.run-node.running strong::before{animation:none}}
.run-step{overflow-wrap:anywhere;border-inline-start:2px solid var(--vscode-panel-border);padding-inline-start:.85rem}
.run-step ul{padding-inline-start:1.2rem}.run-step button{margin:.2rem .25rem .25rem 0}
</style><section aria-label="${this.action} progress"><h2>Progress</h2>
<div class="run-graph" role="group" aria-label="${this.action} stages">${graph}</div></section>
<section class="run-step" aria-label="Selected ${this.action.toLowerCase()} step">${chosen ? `<h3>${escapeHtml(chosen.id)}</h3>` : ""}
${list(diagnostics.map(item => `${item.code} · ${item.message}`))}
${logs.length ? "<h3>Logs</h3>" + list(logs) : ""}
${status.length ? `<h3>SDK status</h3><pre>${escapeHtml(status.join("\n"))}</pre>` : ""}
${refs.length ? `<h3>Run Results</h3><ul>${refs.map((ref, index) => `<li><button data-action="result:${index}" title="${escapeHtml(ref.uri)}">
${escapeHtml(ref.format + " · " + (ref.receiptId ?? ref.identity))}</button>${key(ref) === this.primary ? " · Primary" : ""}</li>`).join("")}</ul>` : ""}
${this.actions.map((action, index) => `<button data-action="result-action:${index}">${escapeHtml(action.title)}</button>`).join("")}</section>`;
    }

    private visibleOutputs(): readonly ArtefactRef[] {
        return this.active ? [...(this.stages.get(this.active)?.outputs.values() ?? [])] : this.outputs;
    }
}

function key(ref: ArtefactRef): string {
    return JSON.stringify([ref.receiptId, ref.uri, ref.identity]);
}

function list(lines: readonly string[]): string {
    return lines.length ? `<ul>${lines.map(line => `<li>${escapeHtml(line)}</li>`).join("")}</ul>` : "";
}
