import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type { TestSelection } from "./ActionContextProtocol";
import type { ReadOnlyViews } from "./ReadOnlyViews";
import type { ArtefactRef, ComparisonView, TargetRef, TestCaseRef, TestCaseResult, TestRunResult, WorkflowProgress } from "./SargaProtocol";
import { readSavedArtefacts } from "./SavedArtefacts";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import type { ContextualActionHandler } from "./VsCodeContextualActions";
import { retryableTestStatuses, VsCodeTestRunView } from "./VsCodeTestRunView";

type TestSubmission = { readonly method: string; readonly input: unknown };
type TestObserver = (progress?: WorkflowProgress, result?: TestRunResult, problem?: string) => void;

export class VsCodeTesting {
    constructor(
        private readonly requests: Pick<SargaRequests, "read" | "run">,
        private readonly views: Pick<ReadOnlyViews, "open" | "presentationPanel" | "updatePresentationPanel" | "openSource">,
        private readonly openEvidence?: (ref: ArtefactRef) => Promise<void>,
    ) {}

    contextualHandlers(): [string, ContextualActionHandler][] {
        return [
            ["test.run", async ({ candidate }) => {
                if (!candidate?.target) throw new Error("Select the exact Sarga test target.");
                await this.runTarget(candidate.target);
            }],
            ["test.run-case", ({ candidate }) => this.runSelection(candidate?.workflow?.test, false)],
            ["test.run-suite", ({ candidate }) => this.runSelection(candidate?.workflow?.test, true)],
            ["test.results", async ({ candidate }) => {
                const cell = selectedResult(candidate?.workflow?.testResult);
                this.openRetained([cell], cell.native?.matrixReceipt);
            }],
            ["test.compare", ({ candidate }) => {
                const cell = selectedResult(candidate?.workflow?.testResult);
                return this.compare(cell.native?.matrixReceipt ?? cell.evidence[0]);
            }],
            ["test.retry", async ({ candidate }) => {
                const cell = selectedResult(candidate?.workflow?.testResult);
                this.openRetained([cell], cell.native?.matrixReceipt);
            }],
        ];
    }

    async openMatrix(matrix: ArtefactRef): Promise<void> {
        try {
            const cells = await this.requests.read<readonly TestCaseResult[]>("sarga/tests/retained", matrix);
            this.openRetained(cells, matrix);
        } catch (failure) {
            this.openRetained([], matrix, failure instanceof Error ? failure.message : String(failure));
        }
    }

    private openRetained(cells: readonly TestCaseResult[], matrix?: ArtefactRef, problem?: string): void {
        const view = this.openView(cells.map(cell => cell.test), undefined, matrix ? () => this.compare(matrix) : undefined);
        view.report(undefined, { id: matrix?.receiptId ?? "selected", cases: cells, diagnostics: [] },
            problem ?? (cells.length ? undefined : "No recorded cases in this test matrix."));
    }

    private async compare(before?: ArtefactRef): Promise<void> {
        if (!before?.target) throw new Error("This selection has no saved test result to compare.");
        const peers = (await this.savedResults(before.target, before.format))
            .filter(ref => before.receiptId ? ref.receiptId !== before.receiptId : ref.uri !== before.uri);
        if (!peers.length) throw new Error("No other saved Sarga test result is available for this target and format.");
        const after = await this.pickReceipt(peers, "Compare Sarga test results with");
        if (!after) return;
        const comparison = await this.requests.read<ComparisonView>("sarga/tests/compare", { before, after, kind: "test" });
        if (!isDeepStrictEqual(comparison.before, before) || !isDeepStrictEqual(comparison.after, after)) {
            throw new Error("Sarga returned a different comparison selection.");
        }
        await this.views.open("Sarga test comparison", [
            `Before · ${before.receiptId ?? before.identity}`, before.uri,
            `After · ${after.receiptId ?? after.identity}`, after.uri, "",
            ...Object.entries(comparison.differences).map(([field, value]) => `${field} · ${value}`),
            ...comparison.diagnostics.map(item => `${item.code}: ${item.message}`),
        ].join("\n"));
    }

    private async runSelection(selection: TestSelection | undefined, suite: boolean): Promise<void> {
        if (!selection || !!selection.suite !== suite) throw new Error("Select the exact Sarga test case or suite.");
        const selected = selection.test;
        const build = selection.build?.build;
        if (selection.build && !isDeepStrictEqual(selection.build.target, selected.target)) {
            throw new Error("The test build belongs to a different target.");
        }
        const current = await this.catalogue(selected.target, build);
        const exact = current.find(test => sameCase(test, selected));
        if (!exact) throw new Error("The selected Sarga case or suite changed. Discover its cases again.");
        const cases = suite ? current.filter(test => test.suite === selected.suite) : [exact];
        this.listCases(selected.target, cases, { build });
    }

    private async runTarget(target: TargetRef): Promise<void> {
        const source = await this.discoverySource(target);
        if (!source) return;
        try {
            const cases = await this.catalogue(target, source.build);
            if (cases.length) this.listCases(target, cases, source);
            else await this.views.open("Sarga Run", "No tests in this scope.");
        } catch (failure) {
            await this.views.open("Sarga Run", failure instanceof Error ? failure.message : String(failure));
        }
    }

    private listCases(target: TargetRef, cases: readonly TestCaseRef[], source: { build?: ArtefactRef }): void {
        this.openView(cases, async (chosen, view) => {
            const current = await this.catalogue(target, source.build);
            if (chosen.some(test => !current.some(candidate => isDeepStrictEqual(candidate, test)))) {
                throw new Error("The selected test catalogue changed. Discover its tests again.");
            }
            const cancellation = new vscode.CancellationTokenSource();
            const detach = view.cancelOnClose(() => cancellation.cancel());
            try {
                for (const test of chosen) {
                    if (cancellation.token.isCancellationRequested) break;
                    await this.execute(() => this.testSelection(test, source), view.report.bind(view), cancellation.token);
                }
            } finally {
                detach.dispose();
                cancellation.dispose();
            }
        });
    }

    private openView(cases: readonly TestCaseRef[],
        submit?: (chosen: readonly TestCaseRef[], view: VsCodeTestRunView) => Promise<void>,
        compare?: () => Promise<void>): VsCodeTestRunView {
        return new VsCodeTestRunView(this.views, cases, submit,
            (cell, view) => this.execute(() => this.reviewRetry(cell), view.report.bind(view)), this.openEvidence, compare);
    }

    private async discoverySource(target: TargetRef): Promise<{ build?: ArtefactRef } | undefined> {
        const builds = await this.testBuilds(target);
        return vscode.window.showQuickPick([
            { label: "Project tests", detail: "Discover declared tests and Gradle tasks", build: undefined },
            ...builds.map(build => ({ label: build.format, detail: build.uri, build })),
        ], { title: "Sarga test discovery source" });
    }

    private async catalogue(target: TargetRef, build?: ArtefactRef): Promise<readonly TestCaseRef[]> {
        const tests = await (build
            ? this.requests.read<readonly TestCaseRef[]>("sarga/tests/discoverBuild", { target, build })
            : this.requests.read<readonly TestCaseRef[]>("sarga/tests/discover", target));
        return tests.filter(test => isDeepStrictEqual(test.target, target));
    }

    private async execute(
        review: () => Promise<TestSubmission | undefined>, observe: TestObserver, token?: vscode.CancellationToken,
    ): Promise<void> {
        let partial: TestRunResult | undefined;
        try {
            const selection = await review();
            if (!selection || token?.isCancellationRequested) return;
            const result = await this.requests.run<TestRunResult>(selection.method, selection.input, "Running Sarga test", update => {
                partial = update.snapshot ?? partial;
                observe(update, update.snapshot);
            }, token);
            observe(undefined, result);
        } catch (failure) {
            if (!(failure instanceof vscode.CancellationError)) {
                observe(undefined, partial, failure instanceof Error ? failure.message : String(failure));
            }
        }
    }

    private async testSelection(test: TestCaseRef, pinned: { build?: ArtefactRef }): Promise<TestSubmission | undefined> {
        const { target } = test;
        if (test.gradleTask && !pinned.build) {
            const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
                "Run the selected Sarga test?", `${test.suite} · ${test.id}`);
            return grant && { method: "sarga/tests/run", input: { cases: [test], destinations: [], grant } };
        }
        const build = pinned.build ?? await this.pickTestBuild(test);
        if (!build) return;
        const cases = await this.catalogue(target, build);
        // A declared case can acquire a different catalogue revision when a build is first selected.
        const bound = cases.find(candidate => sameCase(candidate, test, !!pinned?.build));
        const native = bound?.native;
        if (!bound || !native) throw new Error("The selected build does not declare this test case.");
        const choices = native.cellChoices.filter(choice => choice.availability === "supported" && !choice.prerequisites.length);
        if (choices.length === 0) throw new Error(native.cellChoices.flatMap(choice => choice.prerequisites)[0]?.message
            ?? "Sarga reported no qualified cell for this test and build.");
        const option = (await vscode.window.showQuickPick(choices.map(choice => ({
            label: `${choice.toolchainId} · ${choice.evidenceMode}`,
            description: `${choice.roleIds.join(", ")} · ${choice.destinationId}`,
            detail: `${choice.platform} · ${choice.abi} · ${choice.toolchainRevision}`,
            choice,
        })), { title: "Review Sarga test cell" }))?.choice;
        if (!option) return;
        const destination = native.destinations.find(item => item.id === option.destinationId);
        if (!destination) throw new Error("The SDK did not return the selected test destination.");
        const detail = [
            `${bound.suite} · ${bound.id}`, build.identity, `${option.toolchainId} · ${option.toolchainRevision}`,
            option.evidenceMode, option.roleIds.join(", "), `${destination.id} · ${destination.platform} · ${destination.architecture}`,
        ].join("\n");
        const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
            "Run the selected Sarga test cell?", detail);
        return grant && { method: "sarga/tests/run", input: {
            cases: [bound], build, destinations: [destination], mode: option.evidenceMode,
            roleIds: option.roleIds, choiceIds: [option.choiceId], grant,
        }};
    }

    private async reviewRetry(choice: TestCaseResult): Promise<TestSubmission | undefined> {
        const { target } = choice.test;
        if (!retryableTestStatuses.has(choice.status)) throw new Error("Select a failed or interrupted Sarga test cell.");
        const detail = [
            `${choice.test.suite} · ${choice.test.id}`,
            choice.destination.id, choice.native?.roleId, choice.native?.cellId,
            choice.native?.choice?.toolchainId, choice.native?.choice?.toolchainRevision,
            choice.native?.matrixReceipt?.receiptId, choice.build?.receiptId, choice.build?.identity,
        ].filter(Boolean).join("\n");
        const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
            "Retry the selected Sarga test cell?", detail);
        return grant && { method: "sarga/tests/rerun", input: { selection: choice, grant } };
    }

    private async savedResults(target: TargetRef, format: string): Promise<ArtefactRef[]> {
        const rows = await readSavedArtefacts(this.requests, target, format);
        return rows.filter(row => row.metadata.availability === "current" && row.ref.receiptId && isDeepStrictEqual(row.ref.target, target))
            .map(row => row.ref);
    }

    private async pickReceipt(receipts: readonly ArtefactRef[], title: string): Promise<ArtefactRef | undefined> {
        return (await vscode.window.showQuickPick(receipts.map(ref => ({
            label: ref.receiptId ?? ref.uri, detail: ref.uri, ref,
        })), { title }))?.ref;
    }

    private async testBuilds(target: TargetRef): Promise<ArtefactRef[]> {
        const rows = await readSavedArtefacts(this.requests, target);
        return rows.filter(row => row.metadata.availability === "current" && row.ref.receiptId &&
            (row.ref.format === "jvm-class-archive" || vscode.Uri.parse(row.ref.uri).path.endsWith(".json")))
            .map(row => row.ref);
    }

    private async pickTestBuild(test: TestCaseRef): Promise<ArtefactRef | undefined> {
        const eligible = test.native?.eligibleBuildIds ?? [];
        const builds = (await this.testBuilds(test.target)).filter(ref =>
            eligible.length === 0 || !!ref.receiptId && eligible.includes(ref.receiptId));
        if (!builds.length) throw new Error("Compile the selected Sarga test target to publish a test build receipt.");
        return (await vscode.window.showQuickPick(builds.map(build => ({
            label: build.receiptId ?? build.uri, detail: build.identity, build,
        })), { title: "Sarga test build" }))?.build;
    }

}

function sameCase(current: TestCaseRef, selected: TestCaseRef, revision = true): boolean {
    return current.id === selected.id && current.suite === selected.suite && isDeepStrictEqual(current.target, selected.target) &&
        (!revision || current.native?.catalogueRevision === selected.native?.catalogueRevision);
}

function selectedResult(result: TestCaseResult | undefined): TestCaseResult {
    if (!result) throw new Error("Select an exact retained Sarga test cell.");
    return result;
}
