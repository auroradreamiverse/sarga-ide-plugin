import type { PipelineRun, SharedRunGraph } from "./CreativeProtocol";
import * as vscode from "vscode";
import { isDeepStrictEqual } from "node:util";
import { BuildHierarchyKind, buildItemLabels, type BuildItemReview, type BuildItemReviewQuery } from "./BuildHierarchyProtocol";
import type { ArtefactRef, OperationProgress, RunRef } from "./SargaProtocol";
import { renderRunDebugger, type RunDebuggerObserver, type RunDebuggerState } from "./VsCodeRunDebugger";
import { VsCodeRunProgress, isRunProgressAction, type BuildResultActions } from "./VsCodeRunProgress";
import { cacheSummary, warmCache } from "./VsCodeBuildItemReviewView";
import type { BuildMeasurementSet } from "./BuildMeasurementProtocol";
import { escapeHtml, type ReadOnlyViews } from "./ReadOnlyViews";

export interface AuthoredRunOutcome {
    readonly refreshScope?: string;
    readonly outputPaths: readonly string[];
    readonly log: ArtefactRef;
}

export type AuthoredRunUpdates = {
    readonly authored: (event: OperationProgress<AuthoredRunOutcome>) => void;
    readonly pipeline: (event: OperationProgress<PipelineRun>) => void;
};

export interface AuthoredStageMenu {
    readonly context: (stage: string, review: BuildItemReview) => object | undefined;
    readonly dispose: () => void;
}

export interface AuthoredRunActions {
    readonly build: (review: BuildItemReview) => Promise<void>;
    readonly debug: (review: BuildItemReview, report: RunDebuggerObserver) => Promise<void>;
    readonly stop?: (run: RunRef) => Promise<void>;
    readonly detach?: (run: RunRef) => Promise<void>;
    readonly debugProblem: (review: BuildItemReview) => string | undefined;
    readonly showDebug?: boolean;
}

export type RunObserver = (
    review: BuildItemReview, previous: SharedRunGraph | undefined, receive: (snapshot: SharedRunGraph) => void,
    token: vscode.CancellationToken,
) => Promise<void>;

export async function showAuthoredRunReview(views: ReadOnlyViews, query: BuildItemReviewQuery,
    load: (query: BuildItemReviewQuery) => Promise<BuildItemReview>,
    measurements: (binding: BuildItemReview["measurements"][number]) => Promise<BuildMeasurementSet>,
    run: (review: BuildItemReview, scope: string | undefined, observe: AuthoredRunUpdates) => Promise<AuthoredRunOutcome | void>,
    resultActions?: BuildResultActions,
    stageMenu?: AuthoredStageMenu, observeRun?: RunObserver, actions?: AuthoredRunActions): Promise<void> {
    let review = await load(query);
    let choices = await Promise.all(review.measurements.map(measurements));
    let message = "";
    let cold = false;
    let showOptions = actions?.showDebug ?? false;
    let result: AuthoredRunOutcome | void;
    const progress = new VsCodeRunProgress(resultActions, "Run", stage => stageMenu?.context(stage, review));
    let busy = false;
    let closed = false;
    let observation: SharedRunGraph | undefined;
    let observer: vscode.CancellationTokenSource | undefined;
    let observationVisible = false;
    let debuggerState: RunDebuggerState | undefined;
    let debugGeneration = 0;
    const script = `document.addEventListener("change", event => {
        if (event.target.matches("select[data-input]")) {
            host.postMessage({ action: "input:" + event.target.dataset.input + ":" + event.target.value });
        } else if (event.target.matches("select[data-cache]")) {
            host.postMessage({ action: "cache:" + event.target.value });
        }
    });`;
    const panel = views.presentationPanel("Sarga Run", render(), [], true, event => {
        if (isRunProgressAction(event)) void progress.select(event, update);
        else if (event === "detach-run") observer?.cancel();
        else if (event === "observe-run" && !busy) void attach();
        else if (!busy && !observer) void select(event);
    }, script);
    panel.onDidDispose(() => { closed = true; observer?.cancel(); stageMenu?.dispose(); });
    const update = () => {
        if (!closed) views.updatePresentationPanel(panel, "Sarga Run", render(), [], true, script);
    };

    function canObserve(): boolean {
        return !!observeRun && !!(review.placement || review.item.kind === BuildHierarchyKind.Pipeline);
    }

    async function attach(): Promise<void> {
        if (!observeRun || !canObserve() || observer) return;
        const lifetime = new vscode.CancellationTokenSource();
        observer = lifetime;
        message = "";
        update();
        try {
            await observeRun(review, observation, snapshot => {
                if (closed || observer !== lifetime || lifetime.token.isCancellationRequested) return;
                if (observation?.runId === snapshot.runId && observation.lastSequence > snapshot.lastSequence) return;
                if (!observationVisible || observation?.runId !== snapshot.runId) progress.reset();
                observation = snapshot;
                observationVisible = true;
                progress.showShared(snapshot);
                update();
            }, lifetime.token);
        } catch (failure) {
            if (!(failure instanceof vscode.CancellationError)) message = failure instanceof Error ? failure.message : String(failure);
        } finally {
            observer = undefined;
            lifetime.dispose();
            update();
        }
    }

    async function select(event: string): Promise<void> {
        if (debuggerState && (event === "debug-stop" || event === "debug-detach")) {
            await controlDebugger(event, debuggerState.run);
            return;
        }
        if (event === "run-options") {
            showOptions = !showOptions;
            update();
            return;
        }
        if (event === "cache:warm" || (event === "cache:cold" && review.refreshScope)) {
            cold = event === "cache:cold";
            update();
            return;
        }
        const measurement = /^input:(\d+):(\d+)$/u.exec(event);
        const invoke = actions && (event === "debug" || event === "build");
        if (!measurement && event !== "run" && !invoke) return;
        const problem = event === "debug" ? debugProblem() : undefined;
        if (problem) {
            message = problem;
            update();
            return;
        }
        busy = true;
        message = "";
        update();
        try {
            if (measurement) {
                const index = Number(measurement[1]);
                const binding = choices[index]?.variants[Number(measurement[2])]?.binding;
                if (binding) {
                    const inputs = review.measurements.map((prior, position) => position === index ? binding : prior);
                    review = await load({ ...query, measurements: inputs });
                }
            } else if (!review.diagnostics.length) {
                const current = await load(review.query);
                if (!isDeepStrictEqual(review, current)) {
                    choices = await Promise.all(current.measurements.map(measurements));
                    review = current;
                    cold = cold && !!review.refreshScope;
                    message = "The authored inputs changed. Review the current selection.";
                } else if (!closed && invoke) {
                    if (event === "debug" && actions) {
                        const owner = ++debugGeneration;
                        await actions.debug(current, state => {
                            if (closed || owner !== debugGeneration) return;
                            debuggerState = state;
                            update();
                        });
                    } else {
                        await actions?.build(current);
                    }
                } else if (!closed) {
                    observationVisible = false;
                    progress.reset();
                    result = await run(current, cold ? current.refreshScope : undefined, {
                        authored: event => { progress.report(event); update(); },
                        pipeline: event => { progress.reportPipeline(event); update(); },
                    });
                    if (result) progress.completeOutputs([result.log]);
                }
            }
        } catch (failure) {
            message = failure instanceof Error ? failure.message : String(failure);
        } finally {
            busy = false;
            update();
        }
    }

    async function controlDebugger(event: string, run: RunRef): Promise<void> {
        try {
            const handler = event === "debug-stop" ? actions?.stop : actions?.detach;
            await handler?.(run);
        } catch (failure) {
            message = failure instanceof Error ? failure.message : String(failure);
            update();
        }
    }

    function debugProblem(): string | undefined {
        return actions?.debugProblem(review) ??
            (cold ? "The SDK cannot apply Cold to this debugger build. Choose Warm to review Debug." : undefined);
    }

    function render(): string {
        const fields = review.measurements.map((binding, index) => {
            const set = choices[index];
            if (!set) return "";
            return `<label>${escapeHtml(binding.query.itemSelector + " · " + set.title)}
<select data-input="${index}"${busy ? " disabled" : ""}>${set.variants.map((variant, option) =>
                `<option value="${option}"${isDeepStrictEqual(binding, variant.binding) ? " selected" : ""}>${escapeHtml(variant.label)}</option>`).join("")}</select>
<small>${escapeHtml(binding.variant + " · " + binding.digest.digest)}</small></label>`;
        }).join("");
        const placement = review.placement;
        const identity = placement ? `${placement.pipeline.selector} › ${placement.stage.id}` : review.item.selector;
        const detail = [
            `Target · ${query.target.module} · ${query.target.target}`,
            `Source · ${review.source.uri} · ${review.source.contentDigest}`,
            placement && `Pipeline source · ${placement.source.uri} · ${placement.source.contentDigest}`,
            placement?.stage.dependencies.length && `Predecessor stages · ${placement.stage.dependencies.join(", ")}`,
        ].filter((line): line is string => typeof line === "string");
        const cacheDetail = cold ? cacheSummary(review.refreshScope) : review.refreshScope
            ? cacheSummary() : "This SDK route supports Warm execution.";
        const results = result && [cacheSummary(result.refreshScope), ...result.outputPaths];
        const unavailable = debugProblem();
        const problems = [...review.diagnostics.map(item => item.message), message, showOptions && unavailable].filter((line): line is string => typeof line === "string" && line.length > 0);
        const disabled = busy || !!observer || !!review.diagnostics.length ||
            (!!debuggerState && debuggerState.state !== "Disconnected");
        const more = actions ? `<button data-action="run-options" aria-label="Run actions" aria-expanded="${showOptions}">▾</button>
${showOptions ? `<div aria-label="Run actions">
<button data-action="build"${disabled ? " disabled" : ""}>Build</button>
<button data-action="run"${disabled ? " disabled" : ""}>Run</button>
<button data-action="debug" title="${escapeHtml(unavailable ?? "Debug the reviewed selection")}"${disabled || unavailable ? " disabled" : ""}>Debug</button>
</div>` : ""}` : "";
        return `<style>
header{display:flex;align-items:center;justify-content:space-between}
article{overflow-wrap:anywhere;padding-block:1rem}
label{display:block;margin:.7rem 0}label small{display:block;margin-bottom:.6rem;overflow-wrap:anywhere}
select{font:inherit;margin-inline:.5rem;padding:.35rem;color:var(--vscode-dropdown-foreground);background:var(--vscode-dropdown-background);
border:1px solid var(--vscode-dropdown-border)}button:disabled{opacity:.55}[role=status]{color:var(--vscode-errorForeground)}
</style><header><div><small>${escapeHtml(buildItemLabels[review.item.kind] + " · " + identity)}</small><h1>Run</h1></div>
<div>${canObserve() ? observer ? '<button data-action="detach-run">Detach</button>'
    : '<button data-action="observe-run">Observe Run</button>' : ""}
<button data-action="run"${disabled ? " disabled" : ""}>Run</button>${more}</div></header>
<label>Cache<select data-cache${busy || !review.refreshScope ? " disabled" : ""}>
<option value="warm"${cold ? "" : " selected"}>${warmCache}</option>
<option value="cold"${cold ? " selected" : ""}${review.refreshScope ? "" : " disabled"}>Cold · Refresh</option>
</select><small>${escapeHtml(cacheDetail)}</small></label>
${fields ? `<section><h2>Measurement inputs</h2>${fields}</section>` : ""}
<article aria-label="Run inputs">${detail.map(line => `<p>${escapeHtml(line)}</p>`).join("")}</article>
${progress.render()}${renderRunDebugger(debuggerState)}
${observationVisible && observation?.exit ? `<p>Observed exit ${observation.exit.exitCode} · ${observation.exit.elapsedMillis} ms</p>` : ""}
${results ? `<section aria-label="CLI-reported outputs">${results.map(line => `<p>${escapeHtml(line)}</p>`).join("")}</section>` : ""}
${problems.length ? `<section role="status">${problems.map(line => `<p>${escapeHtml(line)}</p>`).join("")}</section>` : ""}`;
    }
}
