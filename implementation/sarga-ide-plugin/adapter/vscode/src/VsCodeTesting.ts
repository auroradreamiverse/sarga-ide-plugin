import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type { TestSelection } from "./ActionContextProtocol";
import type { ReadOnlyViews } from "./ReadOnlyViews";
import type { ArtefactRef, ComparisonView, TargetRef, TestCaseRef, TestCaseResult, TestRunResult, WorkflowProgress } from "./SargaProtocol";
import { readSavedArtefacts } from "./SavedArtefacts";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { testOutcome } from "./TestOutcome";
import type { ContextualActionHandler } from "./VsCodeContextualActions";
import { VsCodeProjectActions } from "./VsCodeProjectActions";
import { retryableTestStatuses, VsCodeTestRunView } from "./VsCodeTestRunView";

type TestSubmission = { readonly method: string; readonly input: unknown; readonly previous?: TestCaseResult };
type MatrixAction = vscode.QuickPickItem & { readonly cell?: TestCaseResult };

export class VsCodeTesting implements vscode.Disposable {
    readonly retryProfile: vscode.TestRunProfile;
    private readonly controller = vscode.tests.createTestController("sarga", "Sarga");
    private readonly subscriptions: vscode.Disposable[];
    private readonly cases = new Map<string, TestCaseRef>();
    private readonly builds = new Map<string, ArtefactRef>();
    private readonly outcomes = new Map<string, readonly TestCaseResult[]>();

    constructor(
        private readonly projects: Pick<VsCodeProjectActions, "activeTarget">,
        private readonly requests: Pick<SargaRequests, "read" | "run">,
        private readonly output: vscode.LogOutputChannel,
        private readonly views: Pick<ReadOnlyViews, "open" | "presentationPanel" | "updatePresentationPanel" | "openSource">,
        private readonly openEvidence?: (ref: ArtefactRef) => Promise<void>,
    ) {
        this.controller.refreshHandler = async () => {
            try {
                const target = await this.projects.activeTarget(undefined);
                if (target) await this.refreshTarget(target);
            } catch (failure) {
                this.output.warn(String(failure));
            }
        };
        const run = this.controller.createRunProfile("Run Sarga tests", vscode.TestRunProfileKind.Run,
            (request, cancellation) => this.run(request, cancellation), true);
        this.retryProfile = this.controller.createRunProfile("Retry failed Sarga test cells", vscode.TestRunProfileKind.Run,
            (request, cancellation) => this.run(request, cancellation, (item, test) => this.retrySelection(item, test)));
        this.subscriptions = [run, this.retryProfile];
    }

    dispose(): void {
        for (const resource of this.subscriptions) resource.dispose();
        this.controller.dispose();
    }

    contextualHandlers(): [string, ContextualActionHandler][] {
        return [
            ["test.run", async ({ candidate }) => {
                if (!candidate?.target) throw new Error("Select the exact Sarga test target.");
                await this.runTarget(candidate.target);
            }],
            ["test.run-case", ({ candidate }) => this.runSelection(candidate?.workflow?.test, false)],
            ["test.run-suite", ({ candidate }) => this.runSelection(candidate?.workflow?.test, true)],
            ["test.results", ({ candidate }) => this.showCell(selectedResult(candidate?.workflow?.testResult))],
            ["test.compare", ({ candidate }) => {
                const cell = selectedResult(candidate?.workflow?.testResult);
                return this.compare(cell.native?.matrixReceipt ?? cell.evidence[0]);
            }],
            ["test.retry", async ({ candidate }) => {
                const cell = selectedResult(candidate?.workflow?.testResult);
                const item = this.install(cell.test);
                await this.run(new vscode.TestRunRequest([item], undefined, this.retryProfile), undefined,
                    () => this.reviewRetry(cell));
            }],
        ];
    }

    async openMatrix(matrix: ArtefactRef, actions: (cell: TestCaseResult) => Promise<void>): Promise<void> {
        const summary = [matrix.receiptId, matrix.uri, ""];
        const choices: MatrixAction[] = [{ label: "Compare Saved Matrices" }];
        let cells: readonly TestCaseResult[] = [];
        try {
            cells = await this.requests.read<readonly TestCaseResult[]>("sarga/tests/retained", matrix);
        } catch (failure) {
            // Receipt comparison can still succeed when the current test environment no longer admits a retry.
            summary.push(failure instanceof Error ? failure.message : String(failure));
        }
        for (const cell of cells) {
            summary.push(`${cell.test.suite} · ${cell.test.id}`, ...testOutcome([cell]).output, "");
            choices.push({
                label: cell.test.id,
                description: [cell.test.suite, cell.destination.id, cell.native?.roleId, cell.status].filter(Boolean).join(" · "),
                detail: cell.native?.cellId,
                cell,
            });
        }
        await this.views.open("Sarga test matrix", summary.join("\n"));
        const choice = await vscode.window.showQuickPick(choices, { title: "Sarga test matrix cells" });
        if (choice?.cell) await actions(choice.cell);
        else if (choice) await this.compare(matrix);
    }

    private showCell(cell: TestCaseResult): Promise<void> {
        return this.views.open("Sarga test result", [
            `${cell.test.suite} · ${cell.test.id}`, cell.native?.matrixReceipt?.uri, cell.build?.uri,
            ...testOutcome([cell]).output,
        ].filter(Boolean).join("\n"));
    }

    private async compare(before?: ArtefactRef): Promise<void> {
        if (!before?.target) throw new Error("This selection has no saved test result to compare.");
        const peers = (await this.savedResults(before.target, before.format))
            .filter(ref => before.receiptId ? ref.receiptId !== before.receiptId : ref.uri !== before.uri);
        if (!peers.length) throw new Error("No other saved Sarga test result is available for this target and format.");
        const after = await this.pickReceipt(peers, "Compare Sarga test results with");
        if (!after) return;
        const comparison = await this.requests.read<ComparisonView>("sarga/tests/compare", { before, after, kind: "test" });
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
        let cases: readonly TestCaseRef[] = [selected];
        if (suite) {
            const current = await this.catalogue(selected.target, build);
            if (!current.some(test => sameCase(test, selected))) throw new Error("The selected Sarga suite changed. Discover its cases again.");
            cases = current.filter(test => test.suite === selected.suite);
        }
        await this.run(new vscode.TestRunRequest(cases.map(test => this.install(test))), undefined,
            (_item, test) => this.testSelection(test, { build }));
    }

    private async runTarget(target: TargetRef): Promise<void> {
        const source = await this.discoverySource(target);
        if (!source) return;
        const cases = await this.catalogue(target, source.build).catch(async failure => {
            await this.views.open("Sarga Run", failure instanceof Error ? failure.message : String(failure));
            return undefined;
        });
        if (!cases) return;
        if (!cases.length) {
            await this.views.open("Sarga Run", "No tests in this scope.");
            return;
        }
        new VsCodeTestRunView(this.views, cases, async (chosen, view) => {
            const current = await this.catalogue(target, source.build);
            if (chosen.some(test => !current.some(candidate => isDeepStrictEqual(candidate, test)))) {
                throw new Error("The selected test catalogue changed. Discover its tests again.");
            }
            await this.run(new vscode.TestRunRequest(chosen.map(test => this.install(test))), undefined,
                (_item, test) => this.testSelection(test, source), (progress, result, problem) => view.report(progress, result, problem));
        }, (cell, view) => this.run(new vscode.TestRunRequest([this.install(cell.test)]), undefined,
            () => this.reviewRetry(cell), (progress, result, problem) => view.report(progress, result, problem)), this.openEvidence);
    }

    async refreshTarget(target: TargetRef, selectSource = false): Promise<void> {
        const prefix = targetKey(target);
        const previous = this.builds.get(prefix);
        let retained = previous?.target?.workspace.revision === target.workspace.revision &&
            previous?.target?.graphFingerprint === target.graphFingerprint ? previous : undefined;
        if (selectSource) {
            const selection = await this.discoverySource(target);
            if (!selection) return;
            retained = selection.build;
        }
        const cases = await this.catalogue(target, retained);
        if (retained) this.builds.set(prefix, retained);
        else this.builds.delete(prefix);
        for (const [id, prior] of this.cases) {
            if (targetKey(prior.target) !== prefix) continue;
            this.cases.delete(id);
            this.controller.items.delete(id);
        }
        for (const candidate of cases) this.install(candidate);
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

    private install(test: TestCaseRef): vscode.TestItem {
        const id = JSON.stringify([targetKey(test.target), test.suite, test.id]);
        const source = test.native?.source;
        this.cases.set(id, test);
        const existing = this.controller.items.get(id);
        if (existing && existing.uri?.toString() === source) return existing;
        const item = this.controller.createTestItem(id, test.id, source ? vscode.Uri.parse(source) : undefined);
        item.description = `${test.suite} · ${test.target.target}`;
        this.controller.items.add(item);
        return item;
    }

    private async run(
        request: vscode.TestRunRequest, cancellation: vscode.CancellationToken | undefined,
        resolve: (item: vscode.TestItem, test: TestCaseRef) => Promise<TestSubmission | undefined> = (_item, test) => this.testSelection(test),
        observe?: (progress?: WorkflowProgress, result?: TestRunResult, problem?: string) => void,
    ): Promise<void> {
        const run = this.controller.createTestRun(request);
        const items: vscode.TestItem[] = [];
        if (request.include) items.push(...request.include);
        else this.controller.items.forEach(test => items.push(test));
        const excluded = new Set(request.exclude?.map(item => item.id));
        const selected = items.map(item => ({ item, test: this.cases.get(item.id) }));
        try {
            for (const { item, test } of selected) {
                if (!test || excluded.has(item.id)) continue;
                if (cancellation?.isCancellationRequested) {
                    run.skipped(item);
                    continue;
                }
                run.enqueued(item);
                try {
                    const selection = await resolve(item, test);
                    if (!selection || cancellation?.isCancellationRequested) {
                        run.skipped(item);
                        continue;
                    }
                    run.started(item);
                    let partial: TestRunResult | undefined;
                    try {
                        const result = await this.requests.run<TestRunResult>(selection.method, selection.input,
                            "Running Sarga test", update => {
                                partial = update.snapshot ?? partial;
                                observe?.(update, update.snapshot);
                            }, cancellation);
                        this.record(run, item, result, selection.previous);
                        observe?.(undefined, result);
                    } catch (failure) {
                        if (partial?.cases.length) {
                            this.record(run, item, partial, selection.previous);
                            observe?.(undefined, partial, failure instanceof Error ? failure.message : String(failure));
                        } else {
                            throw failure;
                        }
                    }
                } catch (failure) {
                    if (failure instanceof vscode.CancellationError) run.skipped(item);
                    else {
                        const message = failure instanceof Error ? failure.message : String(failure);
                        run.errored(item, new vscode.TestMessage(message));
                        observe?.(undefined, undefined, message);
                    }
                }
            }
        } finally {
            run.end();
        }
    }

    private record(run: vscode.TestRun, item: vscode.TestItem, result: TestRunResult, previous?: TestCaseResult): void {
        const siblings = previous
            ? (this.outcomes.get(item.id) ?? []).filter(cell => !isDeepStrictEqual(cell, previous))
            : [];
        this.outcomes.set(item.id, [...siblings, ...result.cases]);
        this.report(run, item, result.cases);
    }

    private async testSelection(test: TestCaseRef, pinned?: { build?: ArtefactRef }): Promise<TestSubmission | undefined> {
        const { target } = test;
        if (test.gradleTask) {
            const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
                "Run the selected Sarga test?", `${test.suite} · ${test.id}`);
            return grant && { method: "sarga/tests/run", input: { cases: [test], destinations: [], grant } };
        }
        const build = (pinned ? pinned.build : this.builds.get(targetKey(target))) ?? await this.pickTestBuild(target, !pinned);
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

    private async retrySelection(item: vscode.TestItem, test: TestCaseRef): Promise<TestSubmission | undefined> {
        let options = (this.outcomes.get(item.id) ?? []).filter(cell => sameCase(cell.test, test, false) && retryableTestStatuses.has(cell.status));
        if (options.length === 0) {
            const retained = await this.pickRetainedMatrix(test.target);
            if (!retained) return;
            options = retained.filter(cell => sameCase(cell.test, test, false) && retryableTestStatuses.has(cell.status));
            if (options.length === 0) throw new Error("The selected matrix has no retryable failure for this test.");
        }
        const choice = options.length === 1 ? options[0] : (await vscode.window.showQuickPick(options.map(outcome => ({
            label: outcome.destination.id, description: outcome.native?.roleId, outcome,
        })), { title: "Retry a failed Sarga test cell" }))?.outcome;
        if (choice) return this.reviewRetry(choice);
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
        return grant && { method: "sarga/tests/rerun", input: { selection: choice, grant }, previous: choice };
    }

    private async pickRetainedMatrix(target: TargetRef): Promise<readonly TestCaseResult[] | undefined> {
        const retained = await this.savedResults(target, "sarga-test-matrix");
        if (retained.length === 0) throw new Error("No retained test matrix is available for this target.");
        const selected = await this.pickReceipt(retained, "Saved Sarga test matrix");
        return selected && await this.requests.read<readonly TestCaseResult[]>("sarga/tests/retained", selected);
    }

    private async savedResults(target: TargetRef, format: string): Promise<ArtefactRef[]> {
        const rows = await readSavedArtefacts(this.requests, target, format);
        return rows.filter(row => row.metadata.availability === "current" && row.ref.receiptId).map(row => row.ref);
    }

    private async pickReceipt(receipts: readonly ArtefactRef[], title: string): Promise<ArtefactRef | undefined> {
        return (await vscode.window.showQuickPick(receipts.map(ref => ({
            label: ref.receiptId ?? ref.uri, detail: ref.uri, ref,
        })), { title }))?.ref;
    }

    private async testBuilds(target: TargetRef, localOnly = false): Promise<ArtefactRef[]> {
        const rows = await readSavedArtefacts(this.requests, target, localOnly ? "jvm-class-archive" : undefined);
        return rows.filter(row => row.metadata.availability === "current" && row.ref.receiptId &&
            (row.ref.format === "jvm-class-archive" || (!localOnly && vscode.Uri.parse(row.ref.uri).path.endsWith(".json"))))
            .map(row => row.ref);
    }

    private async pickTestBuild(target: TargetRef, localOnly: boolean): Promise<ArtefactRef | undefined> {
        const builds = await this.testBuilds(target, localOnly);
        if (!builds.length) throw new Error("Compile the selected Sarga test target to publish a test build receipt.");
        return (await vscode.window.showQuickPick(builds.map(build => ({
            label: build.receiptId ?? build.uri, detail: build.identity, build,
        })), { title: "Sarga test build" }))?.build;
    }

    private report(run: vscode.TestRun, item: vscode.TestItem, outcomes: readonly TestCaseResult[]): void {
        const outcome = testOutcome(outcomes);
        for (const line of outcome.output) run.appendOutput(`${line}\r\n`, undefined, item);
        switch (outcome.kind) {
            case "failed":
                run.failed(item, outcome.messages.map(message => new vscode.TestMessage(message)));
                break;
            case "errored":
                run.errored(item, new vscode.TestMessage(outcome.message));
                break;
            case "passed":
                run.passed(item);
                break;
            case "skipped":
                run.skipped(item);
                break;
        }
    }
}

function targetKey(target: TargetRef): string {
    return JSON.stringify([target.workspace.root, target.module, target.target]);
}


function sameCase(current: TestCaseRef, selected: TestCaseRef, revision = true): boolean {
    return current.id === selected.id && current.suite === selected.suite && isDeepStrictEqual(current.target, selected.target) &&
        (!revision || current.native?.catalogueRevision === selected.native?.catalogueRevision);
}

function selectedResult(result: TestCaseResult | undefined): TestCaseResult {
    if (!result) throw new Error("Select an exact retained Sarga test cell.");
    return result;
}
