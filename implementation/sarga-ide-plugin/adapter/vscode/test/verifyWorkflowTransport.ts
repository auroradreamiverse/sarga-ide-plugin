import { strict as assert } from "node:assert";
import { PassThrough } from "node:stream";
import * as vscode from "vscode";
import { createMessageConnection, ResponseError } from "vscode-jsonrpc/node";
import { LanguageClient, ProgressType } from "vscode-languageclient/node";
import { OperationPhase, type OperationProgress } from "../src/SargaProtocol";
import { SargaRequests } from "../src/SargaRequests";
import { assertWorkbenchNotification } from "./WorkbenchSelection";

export async function verifyWorkflowTransport(portFile: string): Promise<void> {
    const toServer = new PassThrough();
    const toClient = new PassThrough();
    const server = createMessageConnection(toServer, toClient);
    const output = vscode.window.createOutputChannel("Sarga workflow wire fixture", { log: true });
    const client = new LanguageClient("sarga-workflow-fixture", "Sarga workflow fixture",
        async () => ({ reader: toClient, writer: toServer }), { documentSelector: [], outputChannel: output });
    const cancellation = new vscode.CancellationTokenSource();
    const workflow = new SargaRequests(client, output);
    const completion = { uri: "file:///workspace/build/course-preview.zip", receiptId: "course-preview" };
    const selected = { receiptId: "course-scene", digest: "reviewed-course-scene" };
    const progressType = new ProgressType<OperationProgress<typeof completion>>();
    const received: OperationProgress<typeof completion>[] = [];
    let cancelled = false;
    server.onRequest("initialize", () => ({ capabilities: {} }));
    server.onRequest("shutdown", () => null);
    server.onRequest("sarga/media/preview", (selection: unknown) => {
        assert.deepEqual(selection, selected);
        return { diagnostics: [{ code: "RECEIPT_EXPIRED", severity: "error", message: "Review the current scene receipt." }] };
    });
    server.onRequest("sarga/media/handoffPlan", () => ({ value: null, diagnostics: [] }));
    server.onRequest("sarga/pipelines/graph", () => {
        throw new ResponseError(-32001, "The selected pipeline revision has expired.");
    });
    server.onRequest("sarga/media/render", async (message: { input: unknown; progressToken: string }) => {
        assert.deepEqual(message.input, selected);
        assert.ok(message.progressToken);
        for (const [index, progress] of [15, undefined, 102].entries()) {
            await server.sendProgress(progressType, message.progressToken, {
                operationId: "course-media-review", sequence: index + 1, stage: "render", progress, phase: OperationPhase.Running,
                diagnostics: [], outputs: [],
            });
        }
        return { value: completion, diagnostics: [] };
    });
    let markStarted!: () => void;
    const started = new Promise<void>(resolve => { markStarted = resolve; });
    server.onRequest("sarga/pipelines/run", async (message: { input: unknown }, token) => {
        assert.deepEqual(message.input, selected);
        await new Promise<void>(resolve => {
            const subscription = token.onCancellationRequested(() => {
                subscription.dispose();
                cancelled = true;
                resolve();
            });
            markStarted();
        });
        throw new ResponseError(-32800, "Cancelled at the SDK boundary.");
    });
    server.listen();
    try {
        await client.start();
        await assert.rejects(workflow.read("sarga/media/preview", selected), /RECEIPT_EXPIRED: Review the current scene receipt/u);
        await assert.rejects(workflow.read("sarga/media/handoffPlan", selected), /Sarga server returned no result/u);
        const rendered = await workflow.run<typeof completion>("sarga/media/render", selected, "Reviewing saved render",
            update => received.push(update));
        assert.deepEqual(rendered, completion);
        assert.deepEqual(received.map(event => [event.sequence, event.progress]), [[1, 15], [2, undefined], [3, 102]]);
        await assert.rejects(workflow.run("sarga/pipelines/graph", selected, "Reviewing expired pipeline"),
            /selected pipeline revision has expired/u);

        const running = workflow.run("sarga/pipelines/run", selected, "Reviewing pipeline cancellation", undefined, cancellation.token);
        const rejection = assert.rejects(running, vscode.CancellationError);
        await started;
        cancellation.cancel();
        await rejection;
        assert.equal(cancelled, true);
        await assert.rejects(workflow.run("sarga/pipelines/run", selected, "Cancelled before review", undefined, cancellation.token),
            vscode.CancellationError);

        const command = workflow.command("sarga.test.cancelledWorkflow", async () => { throw new vscode.CancellationError(); });
        try {
            await vscode.commands.executeCommand("sarga.test.cancelledWorkflow");
        } finally {
            command.dispose();
        }
        const unavailable = workflow.command("sarga.test.unavailableReceipt", async () => {
            await workflow.read("sarga/media/preview", selected);
        });
        try {
            const review = vscode.commands.executeCommand("sarga.test.unavailableReceipt");
            await vscode.commands.executeCommand("notifications.showList");
            await assertWorkbenchNotification(portFile, "RECEIPT_EXPIRED: Review the current scene receipt.");
            await vscode.commands.executeCommand("notifications.clearAll");
            await review;
        } finally {
            await vscode.commands.executeCommand("notifications.hideList");
            unavailable.dispose();
        }
    } finally {
        cancellation.dispose();
        await client.dispose();
        server.dispose();
        toServer.destroy();
        toClient.destroy();
        output.dispose();
    }
}
