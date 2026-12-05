import { readFile } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import * as vscode from "vscode";

interface DebugTarget {
    readonly type: string;
    readonly url: string;
    readonly webSocketDebuggerUrl?: string;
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

export async function chooseQuickPickItem(portFile: string, title: string, label: string, check = false): Promise<void> {
    const expression = `[...document.querySelectorAll('.quick-input-widget')].some(widget => {
        if (!widget.getBoundingClientRect().width ||
            !widget.querySelector('.quick-input-title')?.textContent.includes(${JSON.stringify(title)})) return false;
        const rows = [...widget.querySelectorAll('[role="option"], .monaco-list-row')];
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
        if (${JSON.stringify(check)}) {
            const checkbox = row.querySelector('[role="checkbox"], input[type="checkbox"], .monaco-checkbox');
            if (!checkbox) return false;
            if (checkbox.getAttribute('aria-checked') !== 'true' && !(checkbox instanceof HTMLInputElement && checkbox.checked)) {
                checkbox.click();
            }
        } else {
            row.click();
        }
        return true;
    })`;
    await select(portFile, expression, `item "${label}" for "${title}"`);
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

export async function dismissQuickInput(portFile: string, title: string): Promise<void> {
    const expression = `[...document.querySelectorAll('.quick-input-widget')].some(widget =>
        widget.getBoundingClientRect().width &&
        widget.querySelector('.quick-input-title')?.textContent.includes(${JSON.stringify(title)}))`;
    await select(portFile, expression, `quick input "${title}"`);
    await vscode.commands.executeCommand("workbench.action.closeQuickOpen");
}

export async function searchQuickPickItem(portFile: string, title: string, label: string): Promise<void> {
    await fillInputBox(portFile, title, label);
    const expression = `[...document.querySelectorAll('.quick-input-widget')].some(widget => {
        if (!widget.getBoundingClientRect().width ||
            !widget.querySelector('.quick-input-title')?.textContent.includes(${JSON.stringify(title)})) return false;
        const rows = [...widget.querySelectorAll('.monaco-list-row')].filter(row => row.getBoundingClientRect().width);
        return rows.length === 1 && rows[0].querySelector('.monaco-highlighted-label')?.textContent.trim() === ${JSON.stringify(label)};
    })`;
    await select(portFile, expression, `filtered item "${label}" for "${title}"`);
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

async function select(portFile: string, expression: string, selection: string): Promise<void> {
    const socketAddress = await workbenchDebugger(portFile);
    const socket = new WebSocket(socketAddress);
    try {
        await new Promise<void>((complete, fail) => {
            socket.addEventListener("open", () => complete(), { once: true });
            socket.addEventListener("error", () => fail(new Error("Cannot connect to the isolated editor.")), { once: true });
        });
        const deadline = Date.now() + 30_000;
        for (let id = 1; Date.now() < deadline; id++) {
            if (await evaluate(socket, id, expression) === true) return;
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

function evaluate(socket: WebSocket, id: number, expression: string): Promise<unknown> {
    return new Promise((complete, fail) => {
        const timeout = setTimeout(() => {
            socket.removeEventListener("message", receive);
            fail(new Error("The isolated workbench did not reply."));
        }, 5_000);
        function receive(event: MessageEvent): void {
            const reply = JSON.parse(String(event.data)) as { id?: number; result?: { result?: { value?: unknown } } };
            if (reply.id !== id) return;
            clearTimeout(timeout);
            socket.removeEventListener("message", receive);
            complete(reply.result?.result?.value);
        }
        socket.addEventListener("message", receive);
        socket.send(JSON.stringify({ id, method: "Runtime.evaluate", params: { expression, returnByValue: true } }));
    });
}
