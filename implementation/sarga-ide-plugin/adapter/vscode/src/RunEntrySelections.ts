import { createHash } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import type { ActionContextResult, ActionContextSelection, ActionSource } from "./ActionContextProtocol";
import type { ContextualActionInvocation } from "./VsCodeContextualActions";
import type { DebugStartup } from "./VsCodeRunDebugViews";
import type { BuildAction } from "./SargaProtocol";

export type EntryMode = "run" | "debug";

export interface RunEntryReference {
    readonly root: string;
    readonly module: string;
    readonly target: string;
    readonly entry: string;
    readonly role?: string;
    readonly action?: string;
    readonly variant?: string;
    readonly buildEnvironment?: Pick<BuildAction, "platform" | "architecture" | "profile" | "toolchain">;
    readonly family: "game" | "plan" | "operation";
    readonly source?: RunSourcePin;
}

export interface RunSourcePin {
    readonly uri: string;
    readonly range: ActionSource["range"];
    readonly digest: string;
    readonly lineDigest: string;
    readonly column: number;
    readonly selectionDigest: string;
}

export interface SavedRunConfiguration {
    readonly version: 1;
    readonly id: string;
    readonly name: string;
    readonly mode: EntryMode;
    readonly entry: RunEntryReference;
    readonly destinationId: string;
    readonly debugStartup?: DebugStartup;
    readonly arguments: readonly string[];
    readonly revisions: Readonly<Record<string, string>>;
}

export interface OfferedRunEntry {
    readonly reference: RunEntryReference;
    readonly invocation: ContextualActionInvocation;
}

type EntryRoute = readonly [RunEntryReference["family"], EntryMode];

const routes = new Map<string, EntryRoute>([
    ["game.run", ["game", "run"]], ["game.debug", ["game", "debug"]],
    ["source.build-run-entry", ["plan", "run"]], ["source.debug-entry", ["plan", "debug"]],
    ["source.run-declared-operation", ["operation", "run"]],
]);

export function runEntries(context: ActionContextResult, selection: ActionContextSelection, mode: EntryMode,
    source?: RunEntryReference["source"]): OfferedRunEntry[] {
    return context.actions.flatMap(action => {
        const route = routes.get(action.id);
        if (!route || route[1] !== mode || action.diagnostic) return [];
        return action.candidates.flatMap(candidate => {
            const target = candidate.target;
            if (!target || !candidate.entryId || candidate.diagnostic) return [];
            const build = candidate.buildAction;
            const reference: RunEntryReference = {
                root: target.workspace.root, module: target.module, target: target.target, entry: candidate.entryId,
                family: route[0], role: candidate.role, action: build?.id, variant: build?.variant, source,
                buildEnvironment: build && {
                    platform: build.platform, architecture: build.architecture, profile: build.profile, toolchain: build.toolchain,
                },
            };
            return [{ reference, invocation: { selection, scope: context.scope, action, candidate } }];
        });
    });
}

export function sameRunEntry(pinned: RunEntryReference, current: RunEntryReference): boolean {
    return pinned.root === current.root && pinned.module === current.module && pinned.target === current.target &&
        pinned.entry === current.entry && pinned.family === current.family &&
        (!pinned.role || !current.role || pinned.role === current.role) &&
        (!pinned.action || !current.action || pinned.action === current.action) &&
        (!pinned.variant || !current.variant || pinned.variant === current.variant) &&
        (!pinned.buildEnvironment || !current.buildEnvironment ||
            isDeepStrictEqual(pinned.buildEnvironment, current.buildEnvironment));
}

export function sourceDigest(text: string): string {
    return createHash("sha256").update(text, "utf8").digest("hex");
}

export function parseRunArguments(value: string): string[] | undefined {
    try {
        const arguments_: unknown = JSON.parse(value);
        return Array.isArray(arguments_) && arguments_.every(argument => typeof argument === "string")
            ? arguments_ : undefined;
    } catch {
        return undefined;
    }
}

export function pinRunSource(uri: string, text: string, range: ActionSource["range"]): RunSourcePin {
    const lineStart = range.start === 0 ? 0 : text.lastIndexOf("\n", range.start - 1) + 1;
    const lineEnd = text.indexOf("\n", range.start);
    const line = text.slice(lineStart, lineEnd < 0 ? text.length : lineEnd).replace(/\r$/u, "");
    return {
        uri, range, digest: sourceDigest(text), lineDigest: sourceDigest(line), column: range.start - lineStart,
        selectionDigest: sourceDigest(text.slice(range.start, range.end)),
    };
}

export function restoreRunRange(pin: RunSourcePin, text: string): ActionSource["range"] | undefined {
    if (pin.digest === sourceDigest(text)) return pin.range;
    const length = pin.range.end - pin.range.start;
    const candidates: number[] = [];
    let lineStart = 0;
    for (const rawLine of text.split("\n")) {
        const line = rawLine.replace(/\r$/u, "");
        const start = lineStart + pin.column;
        if (pin.column <= line.length && start + length <= text.length &&
            sourceDigest(line) === pin.lineDigest && sourceDigest(text.slice(start, start + length)) === pin.selectionDigest) {
            candidates.push(start);
        }
        lineStart += rawLine.length + 1;
    }
    if (candidates.length !== 1) return undefined;
    return { start: candidates[0], end: candidates[0] + length };
}
