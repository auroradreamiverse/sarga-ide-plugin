import * as vscode from "vscode";
import { ArtefactRef, OperationPhase, TargetRef, TestCaseRef, TestCaseResult, TestRunResult } from "./SargaProtocol";
import { readSavedArtefacts } from "./SavedArtefacts";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { VsCodeProjectActions } from "./VsCodeProjectActions";

export class VsCodeTesting implements vscode.Disposable {
    private readonly controller = vscode.tests.createTestController("sarga", "Sarga");
    private readonly subscriptions: vscode.Disposable[];
    private readonly cases = new Map<string, TestCaseRef>();
    private readonly builds = new Map<string, ArtefactRef>();
    private readonly outcomes = new Map<string, readonly TestCaseResult[]>();

    constructor(
        private readonly projects: VsCodeProjectActions,
        private readonly requests: SargaRequests,
        private readonly output: vscode.LogOutputChannel,
    ) {
        this.controller.refreshHandler = async () => {
            try {
                await this.discover(undefined);
            } catch (failure) {
                this.output.warn(String(failure));
            }
        };
        this.subscriptions = [
            this.requests.command("sarga.discoverTests", location => this.discover(location, true)),
            this.controller.createRunProfile("Run Sarga tests", vscode.TestRunProfileKind.Run,
                (request, cancellation) => this.run(request, cancellation), true),
            this.controller.createRunProfile("Retry failed Sarga test cells", vscode.TestRunProfileKind.Run,
                (request, cancellation) => this.run(request, cancellation, true)),
        ];
    }

    dispose(): void {
        for (const resource of this.subscriptions) resource.dispose();
        this.controller.dispose();
    }

    private async discover(location: unknown, selectSource = false): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const prefix = targetKey(target);
        const previous = this.builds.get(prefix);
        let retained = previous?.target?.workspace.revision === target.workspace.revision &&
            previous?.target?.graphFingerprint === target.graphFingerprint ? previous : undefined;
        if (selectSource) {
            const builds = await this.testBuilds(target);
            const selection = await vscode.window.showQuickPick([
                { label: "Project tests", detail: "Discover declared tests and Gradle tasks" },
                ...builds.map(build => ({ label: build.format, detail: build.uri, build })),
            ], { title: "Sarga test discovery source" });
            if (!selection) return;
            retained = "build" in selection ? selection.build : undefined;
        }
        const cases = retained
            ? await this.requests.read<readonly TestCaseRef[]>("sarga/tests/discoverBuild", { target, build: retained })
            : await this.requests.read<readonly TestCaseRef[]>("sarga/tests/discover", target);
        if (retained) this.builds.set(prefix, retained);
        else this.builds.delete(prefix);
        for (const [id, prior] of this.cases) {
            if (targetKey(prior.target) !== prefix) continue;
            this.cases.delete(id);
            this.controller.items.delete(id);
        }
        for (const candidate of cases) {
            const id = JSON.stringify([prefix, candidate.suite, candidate.id]);
            this.cases.set(id, candidate);
            const source = candidate.native?.source;
            const item = this.controller.createTestItem(id, candidate.id, source ? vscode.Uri.parse(source) : undefined);
            item.description = `${candidate.suite} · ${target.target}`;
            this.controller.items.add(item);
        }
    }

    private async run(
        request: vscode.TestRunRequest, cancellation: vscode.CancellationToken, retry = false,
    ): Promise<void> {
        const run = this.controller.createTestRun(request);
        const items: vscode.TestItem[] = [];
        if (request.include) items.push(...request.include);
        else this.controller.items.forEach(test => items.push(test));
        const excluded = new Set(request.exclude?.map(item => item.id));
        try {
            for (const item of items) {
                const test = this.cases.get(item.id);
                if (!test || excluded.has(item.id)) continue;
                if (cancellation.isCancellationRequested) {
                    run.skipped(item);
                    continue;
                }
                run.enqueued(item);
                try {
                    const selection = retry ? await this.retrySelection(item, test) : await this.testSelection(test);
                    if (!selection || cancellation.isCancellationRequested) {
                        run.skipped(item);
                        continue;
                    }
                    run.started(item);
                    let partial: TestRunResult | undefined;
                    try {
                        const result = await this.requests.run<TestRunResult>(selection.method, selection.input,
                            "Running Sarga test", update => { partial = update.snapshot ?? partial; }, cancellation);
                        this.record(run, item, result);
                    } catch (failure) {
                        if (partial?.cases.length) {
                            this.record(run, item, partial);
                        } else {
                            throw failure;
                        }
                    }
                } catch (failure) {
                    if (failure instanceof vscode.CancellationError) run.skipped(item);
                    else run.errored(item, new vscode.TestMessage(failure instanceof Error ? failure.message : String(failure)));
                }
            }
        } finally {
            run.end();
        }
    }

    private record(run: vscode.TestRun, item: vscode.TestItem, result: TestRunResult): void {
        this.outcomes.set(item.id, result.cases);
        this.report(run, item, result.cases);
    }

    private async testSelection(test: TestCaseRef) {
        const { target } = test;
        if (test.gradleTask) {
            const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
                "Run the selected Sarga test?", `${test.suite} · ${test.id}`);
            return grant && { method: "sarga/tests/run", input: { cases: [test], destinations: [], grant } };
        }
        const build = this.builds.get(targetKey(target)) ?? await this.pickLocalBuild(target);
        if (!build) return;
        const cases = await this.requests.read<readonly TestCaseRef[]>("sarga/tests/discoverBuild", { target, build });
        const bound = cases.find(candidate => candidate.suite === test.suite && candidate.id === test.id);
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

    private async retrySelection(item: vscode.TestItem, test: TestCaseRef) {
        let options = (this.outcomes.get(item.id) ?? []).filter(cell => cell.test.target.graphFingerprint === test.target.graphFingerprint &&
            (cell.status === "failed" || cell.status === "cancelled"));
        if (options.length === 0) {
            const retained = await this.pickRetainedMatrix(test.target);
            if (!retained) return;
            options = retained.filter(cell => cell.test.id === test.id && cell.test.suite === test.suite);
            if (options.length === 0) throw new Error("The selected matrix has no retryable failure for this test.");
        }
        const choice = options.length === 1 ? options[0] : (await vscode.window.showQuickPick(options.map(outcome => ({
            label: outcome.destination.id, description: outcome.native?.roleId, outcome,
        })), { title: "Retry a failed Sarga test cell" }))?.outcome;
        if (!choice) return;
        const target = test.target;
        const detail = [test.id, choice.destination.id, choice.native?.roleId, choice.native?.cellId, choice.native?.choice?.toolchainId, choice.build?.identity]
            .filter(Boolean).join(" · ");
        const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
            "Retry the selected Sarga test cell?", detail);
        return grant && { method: "sarga/tests/rerun", input: { selection: choice, grant } };
    }

    private async pickRetainedMatrix(target: TargetRef): Promise<readonly TestCaseResult[] | undefined> {
        const rows = await readSavedArtefacts(this.requests, target, "sarga-test-matrix");
        const retained = rows.filter(row => row.metadata.availability === "current" && row.ref.receiptId);
        if (retained.length === 0) throw new Error("No retained test matrix is available for this target.");
        const selected = (await vscode.window.showQuickPick(retained.map(row => ({
            label: row.ref.receiptId ?? row.ref.uri, detail: row.ref.uri, ref: row.ref,
        })), { title: "Saved Sarga test matrix" }))?.ref;
        return selected && await this.requests.read<readonly TestCaseResult[]>("sarga/tests/retained", selected);
    }

    private async testBuilds(target: TargetRef, localOnly = false): Promise<ArtefactRef[]> {
        const rows = await readSavedArtefacts(this.requests, target, localOnly ? "jvm-class-archive" : undefined);
        return rows.filter(row => row.metadata.availability === "current" && row.ref.receiptId &&
            (row.ref.format === "jvm-class-archive" || (!localOnly && vscode.Uri.parse(row.ref.uri).path.endsWith(".json"))))
            .map(row => row.ref);
    }

    private async pickLocalBuild(target: TargetRef): Promise<ArtefactRef | undefined> {
        const builds = await this.testBuilds(target, true);
        if (!builds.length) throw new Error("Compile the selected Sarga test target to publish a test build receipt.");
        return (await vscode.window.showQuickPick(builds.map(build => ({
            label: build.receiptId ?? build.uri, detail: build.identity, build,
        })), { title: "Sarga test build" }))?.build;
    }

    private report(run: vscode.TestRun, item: vscode.TestItem, outcomes: readonly TestCaseResult[]): void {
        for (const cell of outcomes) {
            const detail = [cell.destination.id, cell.native?.roleId, cell.status, cell.duration, cell.native?.retryOf]
                .filter(Boolean).join(" · ");
            run.appendOutput(`${detail}\r\n`, undefined, item);
            for (const evidence of cell.evidence) run.appendOutput(`${evidence.format} · ${evidence.uri}\r\n`, undefined, item);
            for (const assertion of cell.native?.assertions ?? []) {
                run.appendOutput(`${assertion.passed ? "Passed" : "Failed"} · ${assertion.id} ${assertion.message ?? ""}\r\n`, undefined, item);
            }
            for (const log of cell.native?.logs ?? []) run.appendOutput(`Log · ${log}\r\n`, undefined, item);
            for (const diagnostic of cell.diagnostics) run.appendOutput(`${diagnostic.code}: ${diagnostic.message}\r\n`, undefined, item);
        }
        const failed = outcomes.filter(cell => cell.status === "failed");
        if (failed.length) {
            run.failed(item, failed.map(cell => new vscode.TestMessage(
                cell.diagnostics.map(item => item.message).join("\n") || `Failed on ${cell.destination.id}`,
            )));
        } else if (outcomes.length > 0 && outcomes.every(cell => cell.status === "passed")) {
            run.passed(item);
        } else if (outcomes.some(cell => cell.taskPhase === OperationPhase.Failed)) {
            run.errored(item, new vscode.TestMessage("The test task failed before reporting an assertion result."));
        } else {
            run.skipped(item);
        }
    }
}

function targetKey(target: TargetRef): string {
    return JSON.stringify([target.workspace.root, target.module, target.target]);
}
