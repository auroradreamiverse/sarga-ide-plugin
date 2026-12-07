import { strict as assert } from "node:assert";
import { setTimeout as delay } from "node:timers/promises";
import type { CancellationToken } from "vscode-jsonrpc/node";

type Choice = string | { label: string; description?: string; detail?: string; picked?: boolean; kind?: number };
type PromptOptions = {
    title?: string; detail?: string; canPickMany?: boolean; value?: string;
    validateInput?: (value: string) => unknown | Promise<unknown>;
};
type PromptKind = "pick" | "dialog" | "input";

interface Prompt {
    readonly kind: PromptKind;
    readonly title?: string;
    readonly detail?: string;
    readonly options: PromptOptions;
    readonly choices: readonly Choice[];
    readonly checked: Set<Choice>;
    finish(value?: unknown): void;
    value: string;
    focus: number;
}

const pending: Prompt[] = [];
export const notifications: string[] = [];

export async function showQuickPick(items: readonly Choice[] | Promise<readonly Choice[]>, options: PromptOptions = {},
    token?: CancellationToken): Promise<unknown> {
    return prompt("pick", options, (await items).filter(item => typeof item === "string" || item.kind !== -1), token);
}

export function showInputBox(options: PromptOptions = {}, token?: CancellationToken): Promise<unknown> {
    return prompt("input", options, [], token);
}

export function showMessage(title: string, ...args: readonly (string | PromptOptions)[]): Promise<unknown> {
    notifications.push(title);
    const options = args.find((item): item is PromptOptions => typeof item !== "string");
    const buttons = args.filter((item): item is string => typeof item === "string");
    return buttons.length ? prompt("dialog", { ...options, title }, buttons) : Promise.resolve();
}

function prompt(kind: PromptKind, options: PromptOptions, choices: readonly Choice[], token?: CancellationToken): Promise<unknown> {
    if (token?.isCancellationRequested) return Promise.resolve();
    return new Promise(resolve => {
        const selected = choices.filter(item => typeof item !== "string" && item.picked);
        const item: Prompt = {
            kind, title: options.title, detail: options.detail, options, choices, checked: new Set(selected),
            value: options.value ?? "", focus: selected.length ? choices.indexOf(selected[0]) : 0,
            finish(value) {
                const index = pending.indexOf(item);
                if (index >= 0) pending.splice(index, 1);
                subscription?.dispose();
                resolve(value);
            },
        };
        const subscription = token?.onCancellationRequested(() => item.finish());
        pending.push(item);
    });
}

export async function until<T>(check: () => T | undefined, description: string, timeout = 3000): Promise<T> {
    const deadline = Date.now() + timeout;
    do {
        const found = check();
        if (found !== undefined) return found;
        await delay(5);
    } while (Date.now() < deadline);
    throw new Error(`Timed out waiting for ${description}. Pending prompts: ${pending.map(item => item.title).join(", ")}`);
}

function find(kind: PromptKind, title?: string, timeout?: number): Promise<Prompt> {
    return until(() => pending.find(item => item.kind === kind && (title === undefined || item.title === title)),
        `${kind} ${title ?? ""}`, timeout);
}

function matches(item: Choice, label: string): boolean {
    return typeof item === "string" ? item === label : [item.label, item.description, item.detail].includes(label);
}

export async function chooseQuickPickItem(_port: string, title: string | undefined, label: string, check = false): Promise<void> {
    const item = await find("pick", title);
    const choice = item.choices.find(value => matches(value, label));
    assert.ok(choice, `Missing ${label} in ${title}: ${item.choices.map(value => typeof value === "string" ? value : value.label).join(", ")}`);
    if (check) item.checked.add(choice);
    else item.finish(choice);
}

export async function chooseDialogButton(_port: string, title: string, label: string, timeout?: number): Promise<void> {
    const item = await find("dialog", title, timeout);
    if (label === "Cancel") item.finish();
    else {
        assert.ok(item.choices.includes(label), `Missing ${label} in ${title}`);
        item.finish(label);
    }
}

export async function dismissQuickInput(_port: string, title?: string): Promise<void> {
    const item = await until(() => pending.find(choice => choice.kind !== "dialog" && choice.title === title), `input ${title}`);
    item.finish();
}

export async function fillInputBox(_port: string, title: string, value: string): Promise<void> {
    const item = await until(() => pending.find(choice => choice.kind !== "dialog" && choice.title === title), `input ${title}`);
    item.value = value;
    if (item.kind === "pick") {
        const index = item.choices.findIndex(choice => matches(choice, value));
        if (index >= 0) item.focus = index;
    }
}

export async function assertInputValidation(_port: string, title: string, message: string): Promise<void> {
    const item = await find("input", title);
    const diagnostic = await item.options.validateInput?.(item.value);
    const text = typeof diagnostic === "object" && diagnostic && "message" in diagnostic ? diagnostic.message : diagnostic;
    assert.ok(typeof text === "string" && text.includes(message), `Expected ${message}; got ${String(text)}`);
}

export async function assertDialog(_port: string, title: string, detail: string, timeout?: number): Promise<void> {
    const item = await find("dialog", title, timeout);
    assert.ok(item.detail?.includes(detail), `Missing ${detail} in ${item.detail}`);
}

export async function assertWorkbenchNotification(_port: string, message: string): Promise<void> {
    await until(() => notifications.find(title => title.includes(message)), `notification ${message}`);
}

export async function assertQuickPickActions(_port: string, title: string, present: readonly string[], absent: readonly string[] = []): Promise<void> {
    const item = await find("pick", title);
    for (const label of present) assert.ok(item.choices.some(choice => matches(choice, label)), label);
    for (const label of absent) assert.ok(!item.choices.some(choice => matches(choice, label)), label);
}

export async function assertFocusedQuickPickItem(_port: string, title: string | undefined, label: string): Promise<void> {
    const item = await find("pick", title);
    assert.ok(item.choices[item.focus] && matches(item.choices[item.focus], label), label);
}

export async function acceptDefaultQuickPickItem(port: string, title: string | undefined, label: string): Promise<void> {
    await assertFocusedQuickPickItem(port, title, label);
    await acceptPrompt();
}

export function focusNext(): void {
    const item = pending.find(item => item.kind === "pick");
    assert.ok(item);
    item.focus = Math.min(item.focus + 1, item.choices.length - 1);
}

export async function acceptPrompt(): Promise<void> {
    const item = pending.find(item => item.kind !== "dialog");
    assert.ok(item, "There is no open editor input to accept.");
    if (item.kind === "input") {
        if (!await item.options.validateInput?.(item.value)) item.finish(item.value);
    } else {
        item.finish(item.options.canPickMany ? [...item.checked] : item.choices[item.focus]);
    }
}

export function resetPrompts(): void {
    for (const item of [...pending]) item.finish();
    notifications.length = 0;
}
