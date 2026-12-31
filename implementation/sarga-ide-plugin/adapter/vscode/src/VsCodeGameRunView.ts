import type * as vscode from "vscode";
import { isDeepStrictEqual } from "node:util";
import type { LaunchInputs } from "./ContextualLaunchSelection";
import { escapeHtml, type ReadOnlyViews } from "./ReadOnlyViews";
import { OperationPhase, type ArtefactRef, type BuildAction, type OperationProgress, type RunDestination, type RunRef,
    type RunSession } from "./SargaProtocol";
import { VsCodeDebugEvidence, type DebugEvidenceActions } from "./VsCodeDebugEvidence";
import { renderRunDebugger, type RunDebuggerObserver, type RunDebuggerState } from "./VsCodeRunDebugger";
import { VsCodeRunProgress, isRunProgressAction, type BuildResultActions } from "./VsCodeRunProgress";

type RunOptions = {
    readonly label: string;
    readonly inputs: LaunchInputs;
    readonly variant?: string;
    readonly saved?: ArtefactRef;
    readonly debug?: boolean;
    readonly configured?: string;
    readonly destinations: () => Promise<readonly RunDestination[]>;
    readonly builds: (destination: RunDestination) => Promise<readonly BuildAction[]>;
    readonly start: (destination: RunDestination, build: BuildAction | undefined, args: readonly string[],
        observe: (event: OperationProgress<RunSession>) => void, debug: RunDebuggerObserver) => Promise<RunSession | void>;
    readonly debugSaved?: (destination: RunDestination, args: readonly string[],
        observe: (event: OperationProgress<RunSession>) => void, debug: RunDebuggerObserver) => Promise<void>;
    readonly attach?: (run: RunRef, debug: RunDebuggerObserver) => Promise<void>;
    readonly detach?: (run: RunRef) => Promise<void>;
    readonly gameplay?: DebugEvidenceActions;
    readonly registerResults?: (show: (run: RunRef) => boolean) => vscode.Disposable;
    readonly cancel: (operation: string) => Promise<void>;
    readonly stop: (run: RunRef) => Promise<void>;
    readonly rerun: (run: RunRef, observe: (event: OperationProgress<RunSession>) => void) => Promise<RunSession | void>;
};

export async function showGameRunView(views: ReadOnlyViews, options: RunOptions, actionsForResult?: BuildResultActions): Promise<void> {
    let offered = await options.destinations();
    const available = (destination: RunDestination) => !hasErrors(destination);
    let destination = options.configured
        ? offered.find(item => item.id === options.configured && available(item))
        : offered.find(item => item.id === "desktop-packaged" && available(item));
    let message = options.configured && !destination ? missingDestination(options.configured, offered)
        : !offered.length ? "The SDK did not report a destination for the selected entry and role." : "";
    let actions = destination ? await options.builds(destination) : [];
    let action = actions.length === 1 ? actions[0] : undefined;
    let args = "";
    let busy = false;
    let closed = false;
    let operation: string | undefined;
    let lastSequence = -1;
    let session: RunSession | undefined;
    let debuggerState: RunDebuggerState | undefined;
    let debugGeneration = 0;
    const gameplay = options.gameplay && new VsCodeDebugEvidence(options.gameplay);
    const observeDebug = (): RunDebuggerObserver => {
        const owner = ++debugGeneration;
        return next => {
            if (owner !== debugGeneration || closed) return;
            debuggerState = next;
            gameplay?.accept(next, update);
            update();
        };
    };
    const progress = new VsCodeRunProgress(actionsForResult, "Run");
    const script = `document.addEventListener("change", event => {
        if (event.target.matches("select[data-choice]")) {
            host.postMessage({ action: event.target.dataset.choice + ":" + event.target.value });
        }
    });
    document.querySelectorAll("textarea").forEach(field => field.addEventListener("blur", () => {
        host.postMessage({ action: "arguments:" + field.value });
    }));`;
    const panel = views.presentationPanel("Sarga Run", render(), [], true, event => { void handle(event); }, script);
    const update = () => {
        if (!closed) views.updatePresentationPanel(panel, "Sarga Run", render(), [], true, script);
    };
    const routing = options.registerResults?.(run => {
        if (closed || !session?.roles.some(role => isDeepStrictEqual(role, run))) return false;
        void progress.select("results", update);
        panel.reveal();
        return true;
    });
    panel.onDidDispose(() => { closed = true; routing?.dispose(); });

    async function handle(event: string): Promise<void> {
        if (gameplay && (event === "gameplay" || /^(capture|runtime-receipt):\d+$/u.test(event))) {
            await gameplay.select(event, update);
            return;
        }
        if (isRunProgressAction(event)) {
            await progress.select(event, update);
            return;
        }
        try {
            if (event === "debug-detach" && debuggerState && options.detach) {
                await options.detach(debuggerState.run);
            } else if (event === "debug-stop" && debuggerState) {
                await stop(debuggerState.run);
            } else if (event === "cancel" && busy && operation) {
                await options.cancel(operation);
            } else if (event.startsWith("attach:") && session?.phase === OperationPhase.Running && options.attach) {
                const run = session.roles[Number(event.slice("attach:".length))];
                if (run) await options.attach(run, observeDebug());
            } else if (event.startsWith("stop:") && session?.phase === OperationPhase.Running) {
                const run = session.roles[Number(event.slice("stop:".length))];
                if (run) await stop(run);
            } else if (!busy) {
                await configure(event);
            }
        } catch (failure) {
            message = failure instanceof Error ? failure.message : String(failure);
            update();
        }
    }

    async function configure(event: string): Promise<void> {
        if (event.startsWith("arguments:")) {
            args = event.slice("arguments:".length);
            return;
        }
        message = "";
        if (event.startsWith("destination:")) {
            const selected = offered[Number(event.slice("destination:".length))];
            if (!selected) return;
            busy = true;
            destination = selected;
            action = undefined;
            actions = [];
            update();
            try {
                actions = hasErrors(selected) ? [] : await options.builds(selected);
                action = actions.length === 1 ? actions[0] : undefined;
            } finally {
                busy = false;
            }
        } else if (event.startsWith("build:")) {
            action = actions[Number(event.slice("build:".length))];
        } else if (event === "run" && canRun()) {
            await start();
        } else if (event === "debug-saved" && options.debugSaved && canRun()) {
            await start(options.debugSaved);
        } else if (event.startsWith("rerun:") && session && session.phase !== OperationPhase.Running) {
            const run = session.roles[Number(event.slice("rerun:".length))];
            if (run) await execute(() => options.rerun(run, observe));
        }
        update();
    }

    async function start(debug?: RunOptions["debugSaved"]): Promise<void> {
        const selected = destination;
        if (!selected) return;
        await execute(async () => {
            const next = await options.destinations();
            const current = next.find(item => item.id === selected.id);
            if (!current || !isDeepStrictEqual(selected, current)) {
                offered = next;
                destination = undefined;
                actions = [];
                action = undefined;
                throw new Error("The selected SDK destination changed. Review the current options.");
            }
            if (action) {
                const refreshed = await options.builds(current);
                if (!refreshed.some(item => isDeepStrictEqual(item, action))) {
                    actions = refreshed;
                    action = undefined;
                    throw new Error("The destination build changed. Review the current SDK action.");
                }
            }
            const values = selected.acceptsArguments ? args.split(/\r?\n/u).filter(Boolean) : [];
            if (!closed) {
                const report = observeDebug();
                return debug ? debug(current, values, observe, report) : options.start(current, action, values, observe, report);
            }
        });
    }

    async function execute(run: () => Promise<RunSession | void>): Promise<void> {
        busy = true;
        operation = undefined;
        lastSequence = -1;
        session = undefined;
        progress.reset();
        update();
        try {
            const completed = await run();
            if (completed) {
                session = completed;
                progress.completeOutputs([...completed.outputs, ...completed.logs], undefined, completed.id);
            }
        } finally {
            busy = false;
            operation = undefined;
            update();
        }
    }

    async function stop(run: RunRef): Promise<void> {
        await options.stop(run);
        if (!session) return;
        const remaining = session.roles.filter(role => role.id !== run.id || role.role !== run.role);
        session = remaining.length
            ? { ...session, roles: remaining }
            : { ...session, phase: OperationPhase.Cancelled };
        update();
    }

    function observe(event: OperationProgress<RunSession>): void {
        if ((operation && operation !== event.operationId) || event.sequence <= lastSequence) return;
        operation = event.operationId;
        lastSequence = event.sequence;
        if (event.snapshot) session = event.snapshot;
        progress.report(event);
        update();
    }

    function canRun(): boolean {
        return (!debuggerState || debuggerState.state === "Disconnected") && session?.phase !== OperationPhase.Running && !busy && !!destination && !hasErrors(destination) && (!!options.saved || (!!action && !hasErrors(action)));
    }

    function render(): string {
        const details = [options.inputs.entry && `Entry · ${options.inputs.entry}`, `Role · ${options.inputs.role}`,
            (action?.variant ?? options.variant) && `Variant · ${action?.variant ?? options.variant}`,
            options.saved && `Receipt · ${options.saved.receiptId ?? options.saved.identity}`,
            action?.native && `Engine · ${action.native.engine} · ${action.native.engineBaseline} · ${action.native.toolchainRevision}`].filter(isString);
        const groups = [...new Set(offered.map(item => item.kind))];
        const choices = groups.map(kind => `<optgroup label="${escapeHtml(kind)}">${offered.map((item, index) =>
            item.kind === kind ? option(index, destination === item, `${item.id} · ${item.platform} · ${item.architecture}`) : "").join("")}</optgroup>`);
        const diagnostics = [message, ...destination?.prerequisites.map(item => item.message) ?? [],
            ...action?.prerequisites.map(item => item.message) ?? []].filter(Boolean);
        const label = options.debug ? "Debug Game" : options.saved ? "Run Saved Build" : "Run Game";
        return `<style>
label{display:block;margin:.75rem 0}label select,label textarea{display:block;min-width:16rem;margin-top:.35rem;color:var(--vscode-dropdown-foreground);background:var(--vscode-dropdown-background);border:1px solid var(--vscode-dropdown-border);font:inherit;padding:.45rem}
header{display:flex;align-items:center;justify-content:space-between}dl{display:grid;grid-template-columns:max-content 1fr;gap:.45rem .8rem}dd{margin:0;overflow-wrap:anywhere}
[role=status]{white-space:pre-wrap;color:var(--vscode-errorForeground)}
</style><header><div><small>${escapeHtml(options.label)}</small><h1>${label}</h1></div>
<div>${busy && operation && session?.phase !== OperationPhase.Running ? '<button data-action="cancel">Cancel</button>' : ""}
<button data-action="run"${canRun() ? "" : " disabled"}>${label}</button>
${options.debugSaved ? `<button data-action="debug-saved"${canRun() ? "" : " disabled"}>Debug</button>` : ""}</div></header>
${options.saved ? "<p>Use the exact saved build.</p>" : options.debug
        ? "<label>Cache<select disabled><option>Warm · Reuse when current</option><option>Cold · Refresh</option></select><small>The SDK cannot apply Cold to this debugger build.</small></label>" : ""}
${details.map(line => `<p>${escapeHtml(line)}</p>`).join("")}
<label>Destination<select data-choice="destination"${busy ? " disabled" : ""}>
<option value="" disabled${destination ? "" : " selected"}>Choose destination</option>${choices.join("")}</select></label>
${options.saved ? "" : `<label>Build<select data-choice="build"${busy ? " disabled" : ""}>
<option value="" disabled${action ? "" : " selected"}>Choose build</option>${actions.map((item, index) =>
        option(index, action === item, [item.variant, item.id, item.toolchain].join(" · "))).join("")}</select></label>`}
${destination?.acceptsArguments ? `<label>Arguments<textarea aria-label="One launch argument per line"${busy ? " disabled" : ""}>${escapeHtml(args)}</textarea></label>` : ""}
${diagnostics.length ? `<p role="status">${escapeHtml(diagnostics.join("\n"))}</p>` : ""}
${progress.render()}${renderRunDebugger(debuggerState)}${gameplay?.render() ?? ""}${session ? renderSession(session, !!options.attach) : ""}`;
    }
}

function option(index: number, selected: boolean, text: string): string {
    return `<option value="${index}"${selected ? " selected" : ""}>${escapeHtml(text)}</option>`;
}

function hasErrors(subject: Pick<RunDestination, "prerequisites">): boolean {
    return subject.prerequisites.some(item => item.severity.toLowerCase() === "error");
}

function missingDestination(configured: string, destinations: readonly RunDestination[]): string {
    const found = destinations.find(item => item.id === configured);
    const reason = found?.prerequisites.map(item => item.message).join(" ") || "The SDK did not report it for the selected entry and role.";
    return `${configured} is unavailable. ${reason} Choose a destination.`;
}

function isString(value: unknown): value is string {
    return typeof value === "string";
}

function renderSession(session: RunSession, attach: boolean): string {
    const roles = session.roles.map((role, index) => {
        const status = `${role.role} · ${role.nativeBinding?.destinationId ?? role.destinationId}`;
        const running = session.phase === OperationPhase.Running;
        const action = running ? "stop" : "rerun";
        return `<li>${escapeHtml(status)} <button data-action="${action}:${index}">${running ? "Stop" : "Rerun"}</button>
${running && attach ? `<button data-action="attach:${index}">Attach Debugger</button>` : ""}</li>`;
    }).join("");
    const evidence = [session.installReceiptId && `Install · ${session.installReceiptId}`,
        session.nativeState && `Start · ${session.nativeState}`, session.readiness && `Readiness · ${session.readiness}`].filter(isString);
    const logs = [...session.logs.map(ref => ref.uri), ...session.liveLogs];
    return `<section><h2>Session</h2>${evidence.map(line => `<p>${escapeHtml(line)}</p>`).join("")}<ul>${roles}</ul>
${logs.length ? `<h3>Runtime logs</h3><ul>${logs.map(uri => `<li>${escapeHtml(uri)}</li>`).join("")}</ul>` : ""}</section>`;
}
