import type { CancellationToken } from "vscode";
import type { Diagnostic, WorkflowReply } from "./SargaProtocol";

interface WorkflowConnection {
    sendRequest<T>(method: string, input?: unknown, cancellation?: CancellationToken): Promise<T>;
}

export async function requestWorkflow<T>(connection: WorkflowConnection, method: string, input: unknown,
    report: (diagnostics: readonly Diagnostic[]) => void, cancellation?: CancellationToken): Promise<T> {
    const args: [unknown?, CancellationToken?] = input === undefined ? [] : [input];
    if (cancellation) args.push(cancellation);
    const reply = await connection.sendRequest<WorkflowReply<T>>(method, ...args);
    report(reply.diagnostics);
    if (reply.value === undefined || reply.value === null) {
        throw new Error(diagnosticMessage(reply.diagnostics) || "The Sarga server returned no result.");
    }
    return reply.value;
}

export function diagnosticMessage(diagnostics: readonly Diagnostic[]): string {
    return diagnostics.map(item => `${item.code}: ${item.message}`).join("\n");
}
