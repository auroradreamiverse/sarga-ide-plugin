import type * as vscode from "vscode";
import { escapeHtml, type ReadOnlyViews } from "./ReadOnlyViews";
import { OperationPhase, type ArtefactRef, type TestCaseRef, type TestRunResult, type WorkflowProgress } from "./SargaProtocol";
import { testOutcome } from "./TestOutcome";

type Editor = Pick<ReadOnlyViews, "presentationPanel" | "updatePresentationPanel" | "openSource">;

export class VsCodeTestRunView {
    private readonly panel: vscode.WebviewPanel;
    private readonly selected = new Set<TestCaseRef>();
    private closed = false;
    private running = false;
    private message = "";
    private operation?: WorkflowProgress;
    private readonly results = new Map<string, TestRunResult>();
    private evidence: ArtefactRef[] = [];

    constructor(
        private readonly editor: Editor,
        private readonly tests: readonly TestCaseRef[],
        private readonly submit: (selection: readonly TestCaseRef[], view: VsCodeTestRunView) => Promise<void>,
        private readonly openEvidence?: (ref: ArtefactRef) => Promise<void>,
    ) {
        this.panel = editor.presentationPanel("Sarga Run", this.render(), [], true, action => void this.interact(action));
        this.panel.onDidDispose(() => { this.closed = true; });
    }

    report(progress?: WorkflowProgress, result?: TestRunResult, message?: string): void {
        if (progress) this.operation = progress;
        if (message) this.message = message;
        if (result) this.results.set(result.id, result);
        this.repaint();
    }

    private repaint(): void {
        if (!this.closed) this.editor.updatePresentationPanel(this.panel, "Sarga Run", this.render(), [], true);
    }

    private async interact(action: string): Promise<void> {
        if (this.closed) return;
        const [kind, index] = action.split(":");
        const test = this.tests[Number(index)];
        if (kind === "evidence") {
            const ref = this.evidence[Number(index)];
            if (ref) await this.openEvidence?.(ref).catch(failure => this.report(undefined, undefined, String(failure)));
            return;
        }
        if (this.running && kind !== "source") return;
        if (kind === "all" || kind === "suite" && test) {
            this.selected.clear();
            for (const candidate of this.tests) {
                if (kind === "all" || candidate.suite === test.suite) this.selected.add(candidate);
            }
        } else if (kind === "case" && test) {
            if (!this.selected.delete(test)) this.selected.add(test);
        } else if (kind === "source" && test) {
            const uri = test.source?.uri ?? test.native?.source;
            if (uri) await this.editor.openSource(uri, test.source, true)
                .catch(failure => this.report(undefined, undefined, String(failure)));
            return;
        } else if (kind === "run" && this.selected.size) {
            this.running = true;
            this.message = "";
            this.operation = undefined;
            this.repaint();
            try {
                await this.submit(this.tests.filter(item => this.selected.has(item)), this);
            } catch (failure) {
                this.message = failure instanceof Error ? failure.message : String(failure);
            } finally {
                this.running = false;
                this.repaint();
            }
            return;
        }
        this.repaint();
    }

    private render(): string {
        const suites = new Map<string, { test: TestCaseRef; index: number }[]>();
        for (const [index, test] of this.tests.entries()) {
            const family = suites.get(test.suite) ?? [];
            family.push({ test, index });
            suites.set(test.suite, family);
        }
        const operation = this.operation;
        const status = operation ? [operation.stage, OperationPhase[operation.phase], operation.detail].filter(Boolean).join(" · ") : "";
        const progress = operation?.progress;
        return `<main><h2>Run Tests</h2><p role="status">${escapeHtml(status || (this.running ? "Reviewing selected tests…" : ""))}</p>
${progress === undefined ? "" : `<progress value="${progress}" max="100"></progress>`}
${this.message ? `<p role="alert">${escapeHtml(this.message)}</p>` : ""}
<button data-action="all">Select All</button>
${[...suites].map(([suite, members]) => `<section><h3>${escapeHtml(suite)}</h3>
<button data-action="suite:${members[0].index}">Select Suite</button>
${members.map(({ test, index }) => `<p><button role="checkbox" aria-checked="${this.selected.has(test)}" data-action="case:${index}">
${escapeHtml(test.id)}</button>
${test.source || test.native?.source ? `<button data-action="source:${index}">Open Source</button>` : ""}</p>`).join("")}</section>`).join("")}
<button data-action="run" ${!this.selected.size || this.running ? "disabled" : ""}>Run Tests</button>${this.renderResults()}</main>`;
    }
    private renderResults(): string {
        this.evidence = [];
        const attempts = [...this.results.values()];
        if (!attempts.length) return "";
        return `<section aria-label="Test Results"><h3>Results</h3>${attempts.map(result =>
            `<section>${result.diagnostics.map(item => `<p>${escapeHtml(`${item.code}: ${item.message}`)}</p>`).join("")}
${result.cases.map(cell => {
    const source = this.tests.findIndex(test => test.id === cell.test.id && test.suite === cell.test.suite);
    return `<article><h4>${escapeHtml(`${cell.test.suite} · ${cell.test.id}`)}</h4>
<pre>${escapeHtml(testOutcome([cell]).output.join("\n"))}</pre>
${source < 0 || !cell.test.source && !cell.test.native?.source ? "" : `<button data-action="source:${source}">Open Source</button>`}
${cell.evidence.map(ref => this.evidenceButton(ref)).join("")}</article>`;
}).join("")}</section>`).join("")}</section>`;
    }

    private evidenceButton(ref: ArtefactRef): string {
        if (!this.openEvidence) return "";
        return `<button data-action="evidence:${this.evidence.push(ref) - 1}">${escapeHtml(ref.format)}</button>`;
    }

}
