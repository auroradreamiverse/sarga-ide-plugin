import { randomUUID } from "node:crypto";
import * as vscode from "vscode";
import { LanguageClient, ProgressType } from "vscode-languageclient/node";
import { ActionGrant, Diagnostic, OperationProgress, WorkflowReply, WorkspaceRef } from "./SargaProtocol";

export class SargaRequests {
    private readonly active = new Map<string, { readonly id: string; readonly title: string; readonly stage: string }>();
    constructor(
        private readonly client: LanguageClient,
        private readonly output: vscode.LogOutputChannel,
    ) {}

    async read<T>(method: string, selection: unknown, cancellation?: vscode.CancellationToken): Promise<T> {
        return this.value(await this.client.sendRequest<WorkflowReply<T>>(method, selection, cancellation));
    }

    run<T>(
        method: string, selection: unknown, title: string,
        observe?: (update: OperationProgress<T>) => void, external?: vscode.CancellationToken,
    ): Promise<T> {
        return Promise.resolve(vscode.window.withProgress({
            title,
            location: vscode.ProgressLocation.Notification,
            cancellable: true,
        }, async (progress, cancellation) => {
            const progressToken = randomUUID();
            let last = 0;
            const combined = new vscode.CancellationTokenSource();
            const sources = [cancellation, external].flatMap(token => {
                if (!token) return [];
                if (token.isCancellationRequested) combined.cancel();
                return [token.onCancellationRequested(() => combined.cancel())];
            });
            const subscription = this.client.onProgress(new ProgressType<OperationProgress<T>>(), progressToken, update => {
                this.log(update.diagnostics);
                this.active.set(progressToken, { id: update.operationId, title, stage: update.stage });
                const percent = typeof update.progress === "number" ? update.progress : last;
                const next = Math.max(last, Math.min(100, percent));
                progress.report({ message: update.stage, increment: next - last });
                last = next;
                observe?.(update);
            });
            try {
                const reply = await this.client.sendRequest<WorkflowReply<T>>(method, { input: selection, progressToken }, combined.token);
                return this.value(reply);
            } catch (failure) {
                if (combined.token.isCancellationRequested) throw new vscode.CancellationError();
                throw failure;
            } finally {
                this.active.delete(progressToken);
                subscription.dispose();
                for (const source of sources) source.dispose();
                combined.dispose();
            }
        }));
    }

    async pickOperation(): Promise<string | undefined> {
        const operations = [...this.active.values()];
        if (!operations.length) {
            void vscode.window.showInformationMessage("There are no active Sarga operations.");
            return undefined;
        }
        const selected = await vscode.window.showQuickPick(operations.map(operation => ({
            label: operation.title, description: operation.stage, detail: operation.id,
        })), { title: "Active Sarga operation" });
        return selected?.detail;
    }

    command(name: string, callback: (...args: unknown[]) => Promise<void>): vscode.Disposable {
        return vscode.commands.registerCommand(name, async (...args: unknown[]) => {
            try {
                await callback(...args);
            } catch (failure) {
                if (failure instanceof vscode.CancellationError) return;
                const message = failure instanceof Error ? failure.message : String(failure);
                this.output.error(message);
                await vscode.window.showErrorMessage(message);
            }
        });
    }

    private value<T>(reply: WorkflowReply<T>): T {
        this.log(reply.diagnostics);
        if (reply.value === undefined || reply.value === null) {
            throw new Error(diagnosticMessage(reply.diagnostics) ||
                "The Sarga server returned no result.");
        }
        return reply.value;
    }

    private log(diagnostics: readonly Diagnostic[]): void {
        for (const diagnostic of diagnostics) {
            const message = `${diagnostic.code}: ${diagnostic.message}`;
            if (diagnostic.severity === "error") this.output.error(message);
            else this.output.info(message);
        }
    }
}

export function diagnosticMessage(diagnostics: readonly Diagnostic[]): string {
    return diagnostics.map(item => `${item.code}: ${item.message}`).join("\n");
}

export async function reviewGrant(
    workspace: WorkspaceRef, action: string, fingerprint: string, title: string, detail: string,
): Promise<ActionGrant | undefined> {
    if (!vscode.workspace.isTrusted) throw new Error("Trust the workspace before running or applying this Sarga action.");
    const approval = await vscode.window.showWarningMessage(title, { modal: true, detail }, "Approve");
    if (approval !== "Approve" || !vscode.workspace.isTrusted) return undefined;
    return { workspace, action, trusted: true, selectionFingerprint: fingerprint, confirmation: randomUUID() };
}
