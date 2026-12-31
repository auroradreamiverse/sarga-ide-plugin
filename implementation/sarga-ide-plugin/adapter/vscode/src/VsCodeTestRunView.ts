import type * as vscode from "vscode";
import { escapeHtml, type ReadOnlyViews } from "./ReadOnlyViews";
import type { TestCaseRef } from "./SargaProtocol";

type Editor = Pick<ReadOnlyViews, "presentationPanel" | "updatePresentationPanel" | "openSource">;

export class VsCodeTestRunView {
    private readonly panel: vscode.WebviewPanel;
    private readonly selected = new Set<TestCaseRef>();
    private closed = false;
    private running = false;
    private message = "";

    constructor(
        private readonly editor: Editor,
        private readonly tests: readonly TestCaseRef[],
        private readonly submit: (selection: readonly TestCaseRef[]) => Promise<void>,
    ) {
        this.panel = editor.presentationPanel("Sarga Run", this.render(), [], true, action => void this.interact(action));
        this.panel.onDidDispose(() => { this.closed = true; });
    }

    private repaint(): void {
        if (!this.closed) this.editor.updatePresentationPanel(this.panel, "Sarga Run", this.render(), [], true);
    }

    private async interact(action: string): Promise<void> {
        if (this.closed || this.running) return;
        const [kind, index] = action.split(":");
        const test = this.tests[Number(index)];
        if (kind === "all" || kind === "suite" && test) {
            this.selected.clear();
            for (const candidate of this.tests) {
                if (kind === "all" || candidate.suite === test.suite) this.selected.add(candidate);
            }
        } else if (kind === "case" && test) {
            if (!this.selected.delete(test)) this.selected.add(test);
        } else if (kind === "source" && test) {
            const uri = test.source?.uri ?? test.native?.source;
            if (uri) await this.editor.openSource(uri, test.source, true);
            return;
        } else if (kind === "run" && this.selected.size) {
            this.running = true;
            this.message = "";
            this.repaint();
            try {
                await this.submit(this.tests.filter(item => this.selected.has(item)));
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
        return `<main><h2>Run Tests</h2><p role="status">${escapeHtml(this.message || (this.running ? "Reviewing or running selected tests…" : ""))}</p>
<button data-action="all">Select All</button>
${[...suites].map(([suite, members]) => `<section><h3>${escapeHtml(suite)}</h3>
<button data-action="suite:${members[0].index}">Select Suite</button>
${members.map(({ test, index }) => `<p><button role="checkbox" aria-checked="${this.selected.has(test)}" data-action="case:${index}">
${escapeHtml(test.id)}</button>
${test.source || test.native?.source ? `<button data-action="source:${index}">Open Source</button>` : ""}</p>`).join("")}</section>`).join("")}
<button data-action="run" ${!this.selected.size || this.running ? "disabled" : ""}>Run Tests</button></main>`;
    }
}
