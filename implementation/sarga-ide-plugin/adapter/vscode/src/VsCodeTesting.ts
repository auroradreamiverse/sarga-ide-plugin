import * as vscode from "vscode";
import { RunDestination, TargetRef, TestCaseRef, TestCaseResult, TestRunResult } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { VsCodeProjectActions } from "./VsCodeProjectActions";

export class VsCodeTesting implements vscode.Disposable {
    private readonly controller = vscode.tests.createTestController("sarga", "Sarga");
    private readonly subscriptions: vscode.Disposable[];
    private readonly cases = new Map<string, TestCaseRef>();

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
            this.requests.command("sarga.discoverTests", location => this.discover(location)),
            this.controller.createRunProfile("Run Sarga tests", vscode.TestRunProfileKind.Run,
                (request, cancellation) => this.run(request, cancellation), true),
        ];
    }

    dispose(): void {
        for (const resource of this.subscriptions) resource.dispose();
        this.controller.dispose();
    }

    private async discover(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const cases = await this.requests.read<readonly TestCaseRef[]>("sarga/tests/discover", target);
        const prefix = targetKey(target);
        for (const [id, prior] of this.cases) {
            if (targetKey(prior.target) !== prefix) continue;
            this.cases.delete(id);
            this.controller.items.delete(id);
        }
        for (const candidate of cases) {
            const id = JSON.stringify([prefix, candidate.suite, candidate.id]);
            this.cases.set(id, candidate);
            const item = this.controller.createTestItem(id, candidate.id);
            item.description = `${candidate.suite} · ${target.target}`;
            this.controller.items.add(item);
        }
    }

    private async run(request: vscode.TestRunRequest, cancellation: vscode.CancellationToken): Promise<void> {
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
                    const target = test.target;
                    const destinations = test.gradleTask ? [] : await this.destinations(target);
                    if (!test.gradleTask && destinations.length === 0) {
                        run.skipped(item);
                        continue;
                    }
                    const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
                        "Run the selected Sarga test?", `${test.suite} · ${test.id}\n${destinations.map(choice => choice.id).join(", ")}`);
                    if (!grant || cancellation.isCancellationRequested) {
                        run.skipped(item);
                        continue;
                    }
                    run.started(item);
                    let partial: TestRunResult | undefined;
                    try {
                        const result = await this.requests.run<TestRunResult>("sarga/tests/run", { cases: [test], destinations, grant },
                            "Running Sarga test", update => { partial = update.snapshot ?? partial; }, cancellation);
                        this.report(run, item, result.cases);
                    } catch (failure) {
                        if (partial?.cases.length) {
                            this.report(run, item, partial.cases);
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

    private report(run: vscode.TestRun, item: vscode.TestItem, outcomes: readonly TestCaseResult[]): void {
        for (const cell of outcomes) {
            const detail = `${cell.destination.id} · ${cell.status}${cell.duration ? ` · ${cell.duration}` : ""}`;
            run.appendOutput(`${detail}\r\n`, undefined, item);
            for (const evidence of cell.evidence) run.appendOutput(`${evidence.format} · ${evidence.uri}\r\n`, undefined, item);
            for (const diagnostic of cell.diagnostics) run.appendOutput(`${diagnostic.code}: ${diagnostic.message}\r\n`, undefined, item);
        }
        const failed = outcomes.filter(cell => cell.status === "failed");
        if (failed.length) {
            run.failed(item, failed.map(cell => new vscode.TestMessage(
                cell.diagnostics.map(item => item.message).join("\n") || `Failed on ${cell.destination.id}`,
            )));
        } else if (outcomes.length > 0 && outcomes.every(cell => cell.status === "passed")) {
            run.passed(item);
        } else if (outcomes.some(cell => cell.taskPhase === "FAILED")) {
            run.errored(item, new vscode.TestMessage("The test task failed before reporting an assertion result."));
        } else {
            run.skipped(item);
        }
    }

    private async destinations(target: TargetRef): Promise<readonly RunDestination[]> {
        const resolved = await this.requests.read<readonly RunDestination[]>("sarga/run/destinations", target);
        return (await vscode.window.showQuickPick(resolved.map(destination => ({
            label: destination.id, description: destination.platform, destination,
        })), { title: "Test destinations", canPickMany: true }))?.map(choice => choice.destination) ?? [];
    }
}

function targetKey(target: TargetRef): string {
    return JSON.stringify([target.workspace.root, target.module, target.target]);
}
