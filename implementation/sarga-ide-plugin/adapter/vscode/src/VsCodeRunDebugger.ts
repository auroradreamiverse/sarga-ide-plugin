import type * as vscode from "vscode";
import { escapeHtml } from "./ReadOnlyViews";
import type { RunRef } from "./SargaProtocol";

export interface RunDebuggerState {
    readonly run: RunRef;
    readonly session: string;
    readonly state: "Starting" | "Running" | "Paused" | "Disconnected";
    readonly reason?: string;
    readonly access?: { readonly mode: string; readonly reason?: string };
    readonly frame?: { readonly label: string; readonly path?: string; readonly line?: number; readonly origin?: string };
    readonly logs: readonly string[];
}

export type RunDebuggerObserver = (state: RunDebuggerState) => void;

type DapMessage = {
    readonly type?: string;
    readonly event?: string;
    readonly command?: string;
    readonly seq?: number;
    readonly request_seq?: number;
    readonly success?: boolean;
    readonly body?: {
        readonly reason?: string;
        readonly output?: string;
        readonly data?: { readonly type?: string; readonly mode?: string; readonly reason?: string };
        readonly stackFrames?: readonly {
            readonly name: string;
            readonly line: number;
            readonly source?: { readonly path: string; readonly origin?: string };
        }[];
    };
};

/** Projects messages from this editor's exact native DAP session back to the originating Run tab. */
export function trackRunDebugger(run: RunRef, session: string, receive: RunDebuggerObserver): vscode.DebugAdapterTracker {
    let current: RunDebuggerState = { run, session, state: "Starting", logs: [] };
    const stackRequests = new Map<number, number>();
    let stop = 0;
    const publish = (next: Partial<RunDebuggerState>) => {
        if (current.state === "Disconnected") return;
        current = { ...current, ...next };
        receive(current);
    };
    return {
        onWillStartSession: () => receive(current),
        onWillReceiveMessage(message: DapMessage) {
            if (message.command === "stackTrace" && message.seq !== undefined) stackRequests.set(message.seq, stop);
        },
        onDidSendMessage(message: DapMessage) {
            if (message.type === "event") {
                if (message.event === "stopped" || message.event === "continued" || message.event === "terminated") {
                    stop++;
                    stackRequests.clear();
                    const state = message.event === "stopped" ? "Paused" : message.event === "continued" ? "Running" : "Disconnected";
                    publish({ state, frame: undefined, reason: message.body?.reason });
                } else if (message.event === "output") {
                    const data = message.body?.data;
                    if (data?.type === "sarga.debug.access" && data.mode) {
                        publish({ access: { mode: data.mode, reason: data.reason } });
                    } else if (typeof message.body?.output === "string") {
                        publish({ logs: [...current.logs.slice(-39), message.body.output.slice(0, 2048)] });
                    }
                }
            } else if (message.command === "configurationDone" && message.success && current.state === "Starting") {
                publish({ state: "Running" });
            } else if (message.command === "stackTrace" && message.request_seq !== undefined) {
                const revision = stackRequests.get(message.request_seq);
                stackRequests.delete(message.request_seq);
                const frame = message.body?.stackFrames?.[0];
                if (message.success && frame && current.state === "Paused" && revision === stop) {
                    publish({ frame: { label: frame.name, path: frame.source?.path, line: frame.line, origin: frame.source?.origin } });
                }
            }
        },
        onError: error => publish({ state: "Disconnected", reason: error.message }),
        onExit: () => publish({ state: "Disconnected", frame: undefined }),
    };
}

export function renderRunDebugger(debug: RunDebuggerState | undefined): string {
    if (!debug) return "";
    const { run, state, reason, access, frame, logs } = debug;
    const location = frame && [frame.origin ?? "Reported frame", frame.label, frame.path && `${frame.path}:${frame.line ?? ""}`]
        .filter(Boolean).join(" · ");
    const active = state !== "Disconnected";
    return `<section aria-label="Debugger"><h2>Debugger</h2>
<p>${escapeHtml(state)}${reason ? ` · ${escapeHtml(reason)}` : ""}</p>
<p>${escapeHtml([run.role, run.destinationId, run.build.identity].join(" · "))}</p>
${access ? `<p>${escapeHtml([access.mode, access.reason].filter(Boolean).join(" · "))}</p>` : ""}
${location ? `<p>${escapeHtml(location)}</p>` : ""}
${active ? '<button data-action="debug-detach">Detach</button><button data-action="debug-stop">Stop</button>' : ""}
${logs.length ? `<details><summary>Debugger logs</summary><pre>${escapeHtml(logs.join(""))}</pre></details>` : ""}</section>`;
}
