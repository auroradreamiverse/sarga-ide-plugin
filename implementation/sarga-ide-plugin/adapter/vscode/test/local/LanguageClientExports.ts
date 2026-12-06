import { strict as assert } from "node:assert";
import type * as vscode from "vscode";
import type { MessageConnection } from "vscode-jsonrpc/node";
import type { LanguageClientOptions } from "vscode-languageclient/node";

export { ProgressType } from "vscode-jsonrpc/node";
export { RenameRequest } from "vscode-languageserver-protocol/node";
export { TextDocumentEdit } from "vscode-languageserver-types";
export const TransportKind = { stdio: 0 };

let connection: MessageConnection | undefined;

export function useLanguageConnection(value: MessageConnection | undefined): void {
    connection = value;
}

/** Replaces the editor-owned language client with the suite's live stdio connection. */
export class LanguageClient {
    private readonly connection = connection;
    private started = false;
    private disposed = false;
    readonly code2ProtocolConverter = {
        asTextDocumentIdentifier: (document: vscode.TextDocument) => ({ uri: document.uri.toString() }),
        asPosition: (position: vscode.Position) => ({ line: position.line, character: position.character }),
    };

    constructor(_id: string, _name: string, _server: unknown, private readonly options: LanguageClientOptions) {}

    reviewRename(document: vscode.TextDocument, position: vscode.Position, name: string, token: vscode.CancellationToken) {
        const middleware = this.options.middleware?.provideRenameEdits;
        assert.ok(middleware, "The adapter must install a review step for native Rename.");
        return middleware(document, position, name, token, () => {
            throw new Error("The native Rename request bypassed review.");
        });
    }

    async start(): Promise<void> {
        assert.ok(this.connection, "The editor fixture needs a live language-server connection.");
        this.started = true;
    }

    onNotification(...args: Parameters<MessageConnection["onNotification"]>) {
        return this.connection?.onNotification(...args) ?? { dispose() {} };
    }

    sendRequest(...args: Parameters<MessageConnection["sendRequest"]>) {
        assert.ok(this.started && !this.disposed && this.connection, "The editor language client is inactive.");
        return this.connection.sendRequest(...args);
    }

    onProgress(...args: Parameters<MessageConnection["onProgress"]>) {
        assert.ok(this.connection);
        return this.connection.onProgress(...args);
    }

    async dispose(): Promise<void> {
        this.disposed = true;
    }
}
