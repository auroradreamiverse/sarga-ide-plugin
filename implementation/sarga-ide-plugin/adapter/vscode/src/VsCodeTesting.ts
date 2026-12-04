import type { RetainedTestMatrix } from "./SargaProtocol";
import * as vscode from "vscode";
import { ArtefactView } from "./CreativeProtocol";
import { readSavedArtefacts } from "./SavedArtefacts";
import { ArtefactSummary, Page, RunDestination, TargetRef, TestCaseRef, TestCaseResult, TestRunResult } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { VsCodeProjectActions } from "./VsCodeProjectActions";

export class VsCodeTesting implements vscode.Disposable {
    private readonly controller = vscode.tests.createTestController("sarga", "Sarga");
    private readonly subscriptions: vscode.Disposable[];
    private readonly cases = new Map<string, TestCaseRef>();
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

    private async discover(location: unknown, chooseNative = false): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const cases = [...await this.requests.read<readonly TestCaseRef[]>("sarga/tests/discover", target)];
        if (chooseNative) {
            const builds = (await readSavedArtefacts(this.requests, target)).filter(editorBuild);
            if (builds.length) {
                const selected = await vscode.window.showQuickPick([
                    { label: "Declared project tests" },
                    ...builds.map(build => ({ label: "Unreal Automation", description: build.ref.receiptId, build: build.ref })),
                ], { title: "Test catalogue" });
                if (selected && "build" in selected) {
                    cases.push(...await this.requests.read<readonly TestCaseRef[]>("sarga/tests/discoverBuild", selected.build));
                }
            }
        }
        const prefix = targetKey(target);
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
        const { target, native } = test;
        if (test.gradleTask) {
            const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
                "Run the selected Sarga test?", `${test.suite} · ${test.id}`);
            return grant && { method: "sarga/tests/run", input: { cases: [test], destinations: [], grant } };
        }
        if (!native) throw new Error("The selected case has no SDK test catalogue entry.");
        const build = await this.build(target, native.eligibleBuildIds ?? []);
        if (!build) return;
        if (native.cellChoices) {
            const catalogue = await this.requests.read<readonly TestCaseRef[]>("sarga/tests/discoverBuild", build);
            const current = catalogue.find(row => row.suite === test.suite && row.id === test.id);
            const choices = current?.native?.cellChoices?.filter(choice =>
                choice.availability === "supported" && !choice.prerequisites.length) ?? [];
            const selected = choices.length === 1 ? choices[0] : (await vscode.window.showQuickPick(choices.map(choice => ({
                label: `${choice.toolchainId} · ${choice.destinationId}`,
                description: `${choice.evidenceMode} · ${choice.roles.join(", ")} · ${choice.platform}/${choice.abi}`,
                choice,
            })), { title: "Qualified test cell" }))?.choice;
            const destination = current?.native?.destinations?.find(option => option.id === selected?.destinationId);
            if (!current || !selected || !destination) return;
            const description = [`${test.suite} · ${test.id}`, build.identity, selected.evidenceMode,
                selected.toolchainId, selected.roles.join(", "), selected.destinationId].join("\n");
            const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
                "Run the reviewed Sarga test cell?", description);
            return grant && { method: "sarga/tests/run", input: { cases: [current], build, destinations: [destination],
                mode: selected.evidenceMode, roleIds: selected.roles, choiceIds: [selected.choiceId], grant } };
        }
        const mode = await this.choose("Test evidence mode", native.modes);
        if (!mode) return;
        const roles = await this.chooseRoles(test.roles);
        if (!roles.length) return;
        const destinations = native.destinations?.length ? native.destinations : await this.destinations(target, native.destinationIds);
        if (!destinations.length) return;
        const detail = [
            `${test.suite} · ${test.id}`, build.identity, mode, roles.join(", "), destinations.map(choice => choice.id).join(", "),
        ].join("\n");
        const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
            "Run the selected Sarga test?", detail);
        return grant && {
            method: "sarga/tests/run", input: { cases: [test], build, destinations, mode, roleIds: roles, grant },
        };
    }

    private async retrySelection(item: vscode.TestItem, test: TestCaseRef) {
        const options = (this.outcomes.get(item.id) ?? []).filter(cell => cell.test.target.graphFingerprint === test.target.graphFingerprint &&
            ["failed", "cancelled", "unexecuted"].includes(cell.status));
        const choice = options.length === 1 ? options[0] : (await vscode.window.showQuickPick(options.map(outcome => ({
            label: outcome.destination.id, description: outcome.native?.roleId, outcome,
        })), { title: "Retry a failed Sarga test cell" }))?.outcome;
        if (!choice) return;
        const target = test.target;
        const prior = choice.native;
        const matrix = prior?.matrixReceipt ? await this.requests.read<RetainedTestMatrix>("sarga/tests/openMatrix",
            { matrixReceipt: prior.matrixReceipt, cellId: prior.cellId, retryPlan: true }) : undefined;
        if (matrix && !matrix.retryPlan) {
            const message = matrix.retryPrerequisites.map(issue => issue.message).join("\n");
            if (message) await vscode.window.showWarningMessage(message);
            return;
        }
        const reviewed = matrix && prior ? { ...choice, native: { ...prior, retainedReview: matrix.retryPlan } } : choice;
        const detail = [test.id, choice.destination.id, prior?.roleId, prior?.cellId,
            matrix?.buildDigest ?? choice.build?.identity, matrix?.toolchainId, matrix?.mode].filter(Boolean).join(" · ");
        const grant = await reviewGrant(target.workspace, "testing.run", target.graphFingerprint,
            "Retry the reviewed Sarga test cell?", detail);
        return grant && { method: "sarga/tests/rerun", input: { selection: reviewed, grant } };
    }

    private async build(target: TargetRef, eligible: readonly string[]) {
        if (eligible.length) {
            const selected = (await readSavedArtefacts(this.requests, target))
                .filter(row => row.metadata.availability === "current" && row.ref.receiptId && eligible.includes(row.ref.receiptId));
            return selected.length === 1 ? selected[0].ref : (await vscode.window.showQuickPick(
                selected.map(row => ({ label: row.ref.format, detail: row.ref.receiptId, ref: row.ref })),
                { title: "Reviewed Sarga test build" }))?.ref;
        }
        const rows: ArtefactView[] = [];
        const seen = new Set<string>();
        let cursor: string | undefined;
        let revision: string | undefined;
        do {
            const page: Page<ArtefactView> = await this.requests.read("sarga/artefacts/list",
                { target, format: "jvm-class-archive", cursor });
            revision ??= page.revision;
            if (page.revision !== revision) throw new Error("The test build inventory changed. Select the test again.");
            rows.push(...page.items);
            cursor = page.next;
            if (cursor && seen.has(cursor)) throw new Error("The SDK repeated a test build page.");
            if (cursor) seen.add(cursor);
        } while (cursor);
        const current = rows.filter(row => row.metadata.availability === "current" && row.ref.receiptId);
        if (!current.length) throw new Error("Compile the selected Sarga test target to publish a test build receipt.");
        return (await vscode.window.showQuickPick(current.map(row => ({
            label: row.ref.receiptId ?? row.ref.uri, detail: row.ref.identity, build: row.ref,
        })), { title: "Sarga test build" }))?.build;
    }

    private async choose(title: string, values: readonly string[]): Promise<string | undefined> {
        return values.length === 1 ? values[0] : vscode.window.showQuickPick([...values], { title });
    }

    private async chooseRoles(roles: readonly string[]): Promise<readonly string[]> {
        return roles.length === 1 ? roles : (await vscode.window.showQuickPick([...roles],
            { title: "Sarga test roles", canPickMany: true })) ?? [];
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
        } else if (outcomes.some(cell => cell.taskPhase === "FAILED")) {
            run.errored(item, new vscode.TestMessage("The test task failed before reporting an assertion result."));
        } else {
            run.skipped(item);
        }
    }

    private async destinations(target: TargetRef, admitted: readonly string[]): Promise<readonly RunDestination[]> {
        const resolved = await this.requests.read<readonly RunDestination[]>("sarga/run/destinationOptions", { target });
        const supported = resolved.filter(destination => admitted.includes(destination.id));
        if (supported.length === 1) return supported;
        return (await vscode.window.showQuickPick(supported.map(destination => ({
            label: destination.id, description: destination.platform, destination,
        })), { title: "Test destinations", canPickMany: true }))?.map(choice => choice.destination) ?? [];
    }
}

function targetKey(target: TargetRef): string {
    return JSON.stringify([target.workspace.root, target.module, target.target]);
}

function editorBuild(row: ArtefactSummary): boolean {
    return row.metadata.availability === "current" && row.ref.receiptId !== undefined &&
        row.metadata.toolchainId?.toLowerCase().includes("unreal") === true && row.ref.uri.endsWith(".json");
}
