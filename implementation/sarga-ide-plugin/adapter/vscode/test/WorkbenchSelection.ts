import { readFile } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import * as vscode from "vscode";

interface DebugTarget {
    readonly type: string;
    readonly url: string;
    readonly webSocketDebuggerUrl?: string;
}

interface ClickPoint {
    readonly x: number;
    readonly y: number;
}

type Selection = true | ClickPoint | { readonly offset: number };

export async function assertDialog(portFile: string, title: string, detail: string): Promise<void> {
    const expression = `[...document.querySelectorAll('[role="dialog"]')].some(dialog =>
        dialog.getBoundingClientRect().width && dialog.textContent.includes(${JSON.stringify(title)}) &&
        dialog.textContent.includes(${JSON.stringify(detail)}))`;
    await select(portFile, expression, `dialog "${title}" with "${detail}"`);
}

export async function chooseDialogButton(portFile: string, title: string, label: string): Promise<void> {
    const expression = `[...document.querySelectorAll('[role="dialog"]')].some(dialog => {
        if (!dialog.getBoundingClientRect().width || !dialog.textContent.includes(${JSON.stringify(title)})) return false;
        const button = [...dialog.querySelectorAll('button, [role="button"]')]
            .find(item => item.textContent.trim() === ${JSON.stringify(label)});
        if (!button) return false;
        button.click();
        return true;
    })`;
    await select(portFile, expression, `button "${label}" for "${title}"`);
}

export async function chooseQuickPickItem(portFile: string, title: string | undefined, label: string, check = false): Promise<void> {
    const expression = `(() => {
        const widget = [...document.querySelectorAll('.quick-input-widget')].find(widget => widget.getBoundingClientRect().width &&
            (${JSON.stringify(title)} === undefined || widget.querySelector('.quick-input-title')?.textContent.includes(${JSON.stringify(title)})));
        if (!widget) return false;
        const rows = [...widget.querySelectorAll('[role="option"], .monaco-list-row')]
            .filter(row => row.getBoundingClientRect().width);
        const row = rows.find(item =>
            [...item.querySelectorAll('.monaco-highlighted-label, .label-description')].some(text =>
                text.textContent.trim() === ${JSON.stringify(label)}));
        if (!row) {
            const field = widget.querySelector('input');
            if (rows.length >= 8 && field && !field.value) {
                field.value = ${JSON.stringify(label.split(" · ").at(-1) ?? label)};
                field.dispatchEvent(new Event('input', { bubbles: true }));
            }
            return false;
        }
        if (!${JSON.stringify(check)}) {
            const active = rows.find(item => item.classList.contains('focused'));
            if (!active) return false;
            return { offset: rows.indexOf(row) - rows.indexOf(active) };
        }
        const checkbox = row.querySelector('[role="checkbox"], input[type="checkbox"], .monaco-checkbox');
        if (!checkbox) return false;
        if (checkbox.getAttribute('aria-checked') === 'true' || checkbox instanceof HTMLInputElement && checkbox.checked) return true;
        const bounds = checkbox.getBoundingClientRect();
        return { x: bounds.left + Math.min(bounds.width / 2, 35), y: bounds.top + bounds.height / 2 };
    })()`;
    const selection = await select(portFile, expression, `item "${label}" for "${title}"`);
    if (selection === true) return;
    if ("offset" in selection) {
        const direction = selection.offset > 0 ? "Next" : "Previous";
        for (let step = 0; step < Math.abs(selection.offset); step++) {
            await vscode.commands.executeCommand(`workbench.action.quickOpenSelect${direction}`);
        }
        await acceptDefaultQuickPickItem(portFile, title, label);
    } else {
        await clickWorkbench(portFile, selection);
    }
}

export async function fillInputBox(portFile: string, title: string, value: string): Promise<void> {
    const expression = `[...document.querySelectorAll('.quick-input-widget')].some(widget => {
        if (!widget.getBoundingClientRect().width ||
            !widget.querySelector('.quick-input-title')?.textContent.includes(${JSON.stringify(title)})) return false;
        const field = widget.querySelector('input');
        if (!field) return false;
        field.value = ${JSON.stringify(value)};
        field.dispatchEvent(new Event('input', { bubbles: true }));
        return true;
    })`;
    await select(portFile, expression, `input box "${title}"`);
}

export async function assertInputValidation(portFile: string, title: string, message: string): Promise<void> {
    const expression = `[...document.querySelectorAll('.quick-input-widget')].some(widget =>
        widget.getBoundingClientRect().width &&
        widget.querySelector('.quick-input-title')?.textContent.includes(${JSON.stringify(title)}) &&
        widget.querySelector('.quick-input-message')?.textContent.includes(${JSON.stringify(message)}))`;
    await select(portFile, expression, `validation "${message}" for "${title}"`);
}

export async function assertWorkbenchNotification(portFile: string, message: string): Promise<void> {
    const expression = `[...document.querySelectorAll('.notification-toast, .notifications-center .notification-list-item')]
        .some(item => item.getBoundingClientRect().width && item.textContent.includes(${JSON.stringify(message)}))`;
    await select(portFile, expression, `notification "${message}"`);
}

export async function dismissQuickInput(portFile: string, title: string): Promise<void> {
    const expression = `[...document.querySelectorAll('.quick-input-widget')].some(widget =>
        widget.getBoundingClientRect().width &&
        widget.querySelector('.quick-input-title')?.textContent.includes(${JSON.stringify(title)}))`;
    await select(portFile, expression, `quick input "${title}"`);
    await vscode.commands.executeCommand("workbench.action.closeQuickOpen");
}

export async function assertQuickPickActions(
    portFile: string, title: string, present: readonly string[], absent: readonly string[],
): Promise<void> {
    const expression = `(() => {
        const widget = [...document.querySelectorAll('.quick-input-widget')].find(item =>
            item.getBoundingClientRect().width &&
            item.querySelector('.quick-input-title')?.textContent.includes(${JSON.stringify(title)}));
        if (!widget) return false;
        const labels = new Set([...widget.querySelectorAll('.monaco-highlighted-label')]
            .map(item => item.textContent.trim()));
        return ${JSON.stringify(present)}.every(label => labels.has(label)) &&
            ${JSON.stringify(absent)}.every(label => !labels.has(label));
    })()`;
    await select(portFile, expression, `actions for "${title}"`);
}

export async function assertFocusedQuickPickItem(portFile: string, title: string | undefined, label: string): Promise<void> {
    const expression = `[...document.querySelectorAll('.quick-input-widget')].some(widget => {
        if (!widget.getBoundingClientRect().width ||
            (${JSON.stringify(title)} !== undefined &&
                !widget.querySelector('.quick-input-title')?.textContent.includes(${JSON.stringify(title)}))) return false;
        const active = widget.querySelector('.monaco-list-row.focused');
        return active && [...active.querySelectorAll('.monaco-highlighted-label, .label-description')]
            .some(text => text.textContent.trim() === ${JSON.stringify(label)});
    })`;
    await select(portFile, expression, `focused item "${label}" for "${title}"`);
}

export async function acceptDefaultQuickPickItem(portFile: string, title: string | undefined, label: string): Promise<void> {
    await assertFocusedQuickPickItem(portFile, title, label);
    await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
}

export async function assertTestExplorerItem(
    portFile: string, label: string, state?: "error" | "failed" | "passed" | "skipped", absent?: string,
): Promise<void> {
    const expression = `(() => {
        const rows = [...document.querySelectorAll('.test-explorer-tree .monaco-list-row')]
            .filter(row => row.getBoundingClientRect().width);
        const labelOf = row => row.querySelector('.label')?.firstChild?.textContent?.trim();
        if (${JSON.stringify(absent ?? "")} && rows.some(row => labelOf(row) === ${JSON.stringify(absent ?? "")})) return false;
        const item = rows.find(row => labelOf(row) === ${JSON.stringify(label)});
        const state = ${JSON.stringify(state ?? "")};
        return !!item && (!state || !!item.querySelector('.computed-state.codicon-testing-' + state + '-icon'));
    })()`;
    await select(portFile, expression, `Test Explorer item "${label}"${state ? ` (${state})` : ""}`);
}

export async function assertSargaTreeItem(portFile: string, label: string, expand = false): Promise<void> {
    const expression = `(() => {
        const pane = [...document.querySelectorAll('.pane')].find(view =>
            view.querySelector('.pane-header')?.textContent?.toLowerCase().includes("sarga projects"));
        const rows = pane?.querySelectorAll('[role="treeitem"]') ?? [];
        const row = [...rows].find(item =>
            item.getBoundingClientRect().width && [...item.querySelectorAll('.monaco-highlighted-label, .label-description')]
                .some(text => text.textContent.trim() === ${JSON.stringify(label)}));
        if (!row) return false;
        if (!${JSON.stringify(expand)} || row.getAttribute('aria-expanded') === 'true') return true;
        const twistie = row.querySelector('.monaco-tl-twistie');
        if (!twistie) return false;
        const rect = twistie.getBoundingClientRect();
        return { x: rect.left + rect.width / 2, y: rect.top + rect.height / 2 };
    })()`;
    const item = await select(portFile, expression, `Sarga project tree item "${label}"`);
    if (item !== true && "x" in item) await clickWorkbench(portFile, item);
}

export async function assertWebview(portFile: string, title: string, condition: string): Promise<void> {
    const socket = new WebSocket(await workbenchDebugger(portFile));
    const contexts = new Map<string, { readonly id: number; readonly session?: string }>();
    const attached = new Set<string>();
    const retainContext = (event: MessageEvent) => {
        const reply = JSON.parse(String(event.data)) as {
            readonly method?: string; readonly sessionId?: string;
            readonly params?: { readonly context?: { readonly id: number }; readonly executionContextId?: number };
        };
        const session = reply.sessionId;
        const context = reply.params?.context;
        if (reply.method === "Runtime.executionContextCreated" && context) {
            contexts.set(`${session}:${context.id}`, { id: context.id, session });
        } else if (reply.method === "Runtime.executionContextDestroyed") {
            contexts.delete(`${session}:${reply.params?.executionContextId}`);
        } else if (reply.method === "Runtime.executionContextsCleared") {
            for (const [key, value] of contexts) if (value.session === session) contexts.delete(key);
        }
    };
    socket.addEventListener("message", retainContext);
    try {
        await new Promise<void>((complete, fail) => {
            socket.addEventListener("open", () => complete(), { once: true });
            socket.addEventListener("error", () => fail(new Error("Cannot connect to the isolated editor.")), { once: true });
        });
        let id = 0;
        await request(socket, ++id, "Runtime.enable", {});
        const expression = `document.title === ${JSON.stringify(title)} && Boolean(${condition})`;
        const deadline = Date.now() + 30_000;
        while (Date.now() < deadline) {
            const targets = await request(socket, ++id, "Target.getTargets", {}) as {
                readonly targetInfos: readonly { readonly targetId: string; readonly type: string }[];
            };
            for (const target of targets.targetInfos) {
                if (target.type !== "iframe" || attached.has(target.targetId)) continue;
                attached.add(target.targetId);
                const session = await request(socket, ++id, "Target.attachToTarget", {
                    targetId: target.targetId, flatten: true,
                }).catch(() => undefined) as { readonly sessionId: string } | undefined;
                if (session) await request(socket, ++id, "Runtime.enable", {}, session.sessionId).catch(() => undefined);
            }
            for (const context of contexts.values()) {
                const reply = await request(socket, ++id, "Runtime.evaluate", {
                    expression, contextId: context.id, returnByValue: true, userGesture: true,
                }, context.session).catch(() => undefined) as { readonly result?: { readonly value?: unknown } } | undefined;
                if (reply?.result?.value === true) return;
            }
            await delay(50);
        }
        throw new Error(`The isolated editor did not show the expected content in "${title}": ${condition}`);
    } finally {
        socket.close();
    }
}

async function select(portFile: string, expression: string, selection: string): Promise<Selection> {
    const socketAddress = await workbenchDebugger(portFile);
    const socket = new WebSocket(socketAddress);
    try {
        await new Promise<void>((complete, fail) => {
            socket.addEventListener("open", () => complete(), { once: true });
            socket.addEventListener("error", () => fail(new Error("Cannot connect to the isolated editor.")), { once: true });
        });
        const deadline = Date.now() + 30_000;
        for (let id = 1; Date.now() < deadline; id++) {
            const result = await evaluate(socket, id, expression);
            if (result === true) return result;
            if (result && typeof result === "object") {
                if ("offset" in result && typeof result.offset === "number") return { offset: result.offset };
                if ("x" in result && "y" in result && typeof result.x === "number" && typeof result.y === "number") {
                    return { x: result.x, y: result.y };
                }
            }
            await delay(50);
        }
        const shown = await evaluate(socket, -1, `[...document.querySelectorAll('.quick-input-widget, [role="dialog"]')]
            .filter(widget => widget.getBoundingClientRect().width)
            .map(widget => ({ title: widget.querySelector('.quick-input-title')?.textContent,
                value: widget.querySelector('input')?.value,
                options: [...widget.querySelectorAll('.monaco-list-row, button')].map(row => row.textContent.trim()).slice(0, 15),
            }))`);
        throw new Error(`The isolated editor did not show the ${selection}. Visible controls: ${JSON.stringify(shown)}`);
    } finally {
        socket.close();
    }
}

async function clickWorkbench(portFile: string, point: ClickPoint): Promise<void> {
    const socket = new WebSocket(await workbenchDebugger(portFile));
    try {
        await new Promise<void>((complete, fail) => {
            socket.addEventListener("open", () => complete(), { once: true });
            socket.addEventListener("error", () => fail(new Error("Cannot connect to the isolated editor.")), { once: true });
        });
        await request(socket, 1, "Input.dispatchMouseEvent", { ...point, type: "mouseMoved" });
        await request(socket, 2, "Input.dispatchMouseEvent", { ...point, type: "mousePressed", button: "left", buttons: 1, clickCount: 1 });
        await request(socket, 3, "Input.dispatchMouseEvent", { ...point, type: "mouseReleased", button: "left", clickCount: 1 });
    } finally {
        socket.close();
    }
}

async function workbenchDebugger(portFile: string): Promise<string> {
    const deadline = Date.now() + 10_000;
    while (Date.now() < deadline) {
        const port = Number((await readFile(portFile, "utf8").catch(() => "")).split("\n")[0]);
        if (Number.isInteger(port) && port > 0) {
            const response = await fetch(`http://127.0.0.1:${port}/json/list`);
            const targets = await response.json() as DebugTarget[];
            const page = targets.find(target => target.type === "page" && target.url.includes("workbench.html"));
            if (page?.webSocketDebuggerUrl) return page.webSocketDebuggerUrl;
        }
        await delay(50);
    }
    throw new Error("Cannot find the isolated VS Code workbench.");
}

async function evaluate(socket: WebSocket, id: number, expression: string): Promise<unknown> {
    const reply = await request(socket, id, "Runtime.evaluate", { expression, returnByValue: true });
    return (reply as { result?: { value?: unknown } })?.result?.value;
}

function request(socket: WebSocket, id: number, method: string, params: object, sessionId?: string): Promise<unknown> {
    return new Promise((complete, fail) => {
        const timeout = setTimeout(() => {
            socket.removeEventListener("message", receive);
            fail(new Error("The isolated workbench did not reply."));
        }, 5_000);
        function receive(event: MessageEvent): void {
            const reply = JSON.parse(String(event.data)) as { id?: number; result?: unknown; error?: { message: string } };
            if (reply.id !== id) return;
            clearTimeout(timeout);
            socket.removeEventListener("message", receive);
            if (reply.error) fail(new Error(reply.error.message));
            else complete(reply.result);
        }
        socket.addEventListener("message", receive);
        socket.send(JSON.stringify({ id, method, params, sessionId }));
    });
}
