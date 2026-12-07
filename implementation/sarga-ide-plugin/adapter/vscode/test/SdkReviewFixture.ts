import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import { OperationPhase } from "../src/SargaProtocol";
import type { ActionGrant, ArtefactRef, OperationProgress, TargetRef } from "../src/SargaProtocol";

export type ReviewReply = {
    readonly method: string;
    readonly input: unknown;
    readonly result: unknown;
    readonly grantAction?: string;
    readonly grantFingerprint?: string;
    readonly grantOnly?: boolean;
    readonly progress?: readonly ArtefactRef[];
    readonly snapshot?: unknown;
    readonly failure?: Error;
};

/** Replays the SDK request boundary while the workbench presents its real controls and evidence. */
export function sdkReviews(target: TargetRef, replies: readonly ReviewReply[]) {
    let consumed = 0;
    function take(method: string, input: unknown): ReviewReply {
        const reply = replies[consumed++];
        assert.ok(reply, `Unexpected SDK request: ${method}`);
        assert.equal(method, reply.method);
        if (reply.grantAction) {
            const { grant, ...selection } = (reply.grantOnly ? { grant: input } : input) as { grant: ActionGrant };
            assert.ok(grant.confirmation);
            assert.deepEqual({ ...grant, confirmation: undefined }, {
                workspace: target.workspace, action: reply.grantAction, trusted: true,
                selectionFingerprint: reply.grantFingerprint ?? target.graphFingerprint, confirmation: undefined,
            });
            assert.deepEqual(selection, reply.input);
        } else {
            assert.deepEqual(input, reply.input);
        }
        return reply;
    }
    return {
        requests: {
            command: (name: string, callback: (...args: unknown[]) => Promise<void>) =>
                vscode.commands.registerCommand(name, callback),
            async read<T>(method: string, input: unknown): Promise<T> {
                const reply = take(method, input);
                if (reply.failure) throw reply.failure;
                return reply.result as T;
            },
            async run<T>(method: string, input: unknown, _title: string, observe?: (update: OperationProgress<T>) => void): Promise<T> {
                const reply = take(method, input);
                if (reply.progress || reply.snapshot) observe?.({ operationId: "creative-progress", sequence: 1, stage: "publish",
                    phase: OperationPhase.Running, diagnostics: [], outputs: reply.progress ?? [], snapshot: reply.snapshot as T });
                if (reply.failure) throw reply.failure;
                return reply.result as T;
            },
        },
        verify(): void {
            assert.equal(consumed, replies.length);
        },
        next(): string {
            return replies[consumed]?.method ?? "all reviewed requests consumed";
        },
    };
}
