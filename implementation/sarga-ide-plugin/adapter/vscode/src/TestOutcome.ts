import { OperationPhase } from "./SargaProtocol";
import type { TestCaseResult } from "./SargaProtocol";

type TestOutcome = { readonly output: readonly string[] } & (
    { readonly kind: "failed"; readonly messages: readonly string[] } |
    { readonly kind: "errored"; readonly message: string } |
    { readonly kind: "passed" | "skipped" }
);

export function testOutcome(cells: readonly TestCaseResult[]): TestOutcome {
    const output: string[] = [];
    for (const cell of cells) {
        output.push([cell.destination.id, cell.native?.roleId, cell.status, cell.duration, cell.native?.retryOf]
            .filter(Boolean).join(" · "));
        for (const evidence of cell.evidence) output.push(`${evidence.format} · ${evidence.uri}`);
        for (const assertion of cell.native?.assertions ?? []) {
            output.push(`${assertion.passed ? "Passed" : "Failed"} · ${assertion.id} ${assertion.message ?? ""}`);
        }
        for (const log of cell.native?.logs ?? []) output.push(`Log · ${log}`);
        for (const diagnostic of cell.diagnostics) output.push(`${diagnostic.code}: ${diagnostic.message}`);
    }

    const failed = cells.filter(cell => cell.status === "failed");
    if (failed.length) return {
        kind: "failed", output,
        messages: failed.map(cell =>
            cell.diagnostics.map(item => item.message).join("\n") || `Failed on ${cell.destination.id}`),
    };
    if (cells.length > 0 && cells.every(cell => cell.status === "passed")) return { kind: "passed", output };
    if (cells.some(cell => cell.taskPhase === OperationPhase.Failed)) return {
        kind: "errored", output, message: "The test task failed before reporting an assertion result.",
    };
    return { kind: "skipped", output };
}
