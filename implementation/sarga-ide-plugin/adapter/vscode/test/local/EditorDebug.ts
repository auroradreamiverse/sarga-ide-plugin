import { strict as assert } from "node:assert";
import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { Emitter, StreamMessageReader } from "vscode-jsonrpc/node";
import { showMessage } from "./EditorPrompts";

type Configuration = { readonly type: string; readonly request: string; readonly name: string };
type Session = { id: string; configuration: Configuration };
type Message = {
    type: string; seq?: number; request_seq?: number; command?: string;
    arguments?: unknown; success?: boolean;
};
type Tracker = { onWillReceiveMessage?(message: Message): void; onDidSendMessage?(message: Message): void };

export class DebugAdapterExecutable {
    constructor(readonly command: string, readonly args: readonly string[]) {}
}

const descriptors = new Map<string, { createDebugAdapterDescriptor(session: Session): DebugAdapterExecutable }>();
const trackers = new Map<string, { createDebugAdapterTracker(session: Session): Tracker }>();
const terminated = new Emitter<Session>();

export const debug = {
    activeDebugSession: undefined as Session | undefined,
    registerDebugAdapterDescriptorFactory(type: string, factory: Parameters<typeof descriptors.set>[1]) {
        descriptors.set(type, factory);
        return { dispose: () => { descriptors.delete(type); } };
    },
    registerDebugAdapterTrackerFactory(type: string, factory: Parameters<typeof trackers.set>[1]) {
        trackers.set(type, factory);
        return { dispose: () => { trackers.delete(type); } };
    },
    registerDebugConfigurationProvider() { return { dispose() {} }; },
    onDidTerminateDebugSession: terminated.event,
    onDidChangeActiveDebugSession: new Emitter<Session | undefined>().event,
    async startDebugging(_folder: unknown, configuration: Configuration): Promise<boolean> {
        const session = { id: randomUUID(), configuration };
        const descriptor = descriptors.get(configuration.type)?.createDebugAdapterDescriptor(session);
        assert.ok(descriptor, "The approved launch did not create an adapter descriptor.");
        const tracker = trackers.get(configuration.type)?.createDebugAdapterTracker(session);
        const child = spawn(descriptor.command, descriptor.args, { stdio: "pipe" });
        const reader = new StreamMessageReader(child.stdout);
        const pending = new Map<number, (reply: Message) => void>();
        let sequence = 0;
        const listener = reader.listen(frame => {
            const message = frame as unknown as Message;
            tracker?.onDidSendMessage?.(message);
            if (message.request_seq !== undefined) pending.get(message.request_seq)?.(message);
        });
        let fail!: (failure: Error) => void;
        const exited = new Promise<never>((_, reject) => { fail = reject; });
        // A process exit is exceptional while a request is pending.
        void exited.catch(() => {});
        child.once("error", fail);
        child.once("exit", code => fail(new Error(`The local debug adapter exited with code ${code}.`)));
        child.stderr.resume();
        const request = async (command: string, args: unknown) => {
            const seq = ++sequence;
            const message = { seq, type: "request", command, arguments: args };
            const received = new Promise<Message>(resolve => pending.set(seq, resolve));
            const deadline = setTimeout(() => fail(new Error(`The local debug adapter did not answer ${command}.`)), 4000);
            try {
                const body = JSON.stringify(message);
                tracker?.onWillReceiveMessage?.(JSON.parse(body) as Message);
                await new Promise<void>((complete, reject) => {
                    child.stdin.write(`Content-Length: ${Buffer.byteLength(body)}\r\n\r\n${body}`,
                        failure => failure ? reject(failure) : complete());
                });
                return await Promise.race([received, exited]);
            } finally {
                clearTimeout(deadline);
                pending.delete(seq);
            }
        };
        try {
            assert.equal((await request("initialize", { adapterID: configuration.type, linesStartAt1: true })).success, true);
            const reply = await request(configuration.request, configuration);
            if (reply.success) return true;
            await showMessage("Internal error.", { title: "Internal error." }, "Cancel");
            return false;
        } finally {
            listener.dispose();
            child.stdin.end();
            child.kill();
            terminated.fire(session);
        }
    },
};
