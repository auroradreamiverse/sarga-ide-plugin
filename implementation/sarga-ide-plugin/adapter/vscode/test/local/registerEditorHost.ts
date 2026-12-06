import { join } from "node:path";
import { pathToFileURL } from "node:url";

export function registerEditorHost(): void {
    const { registerHooks } = require("node:module") as {
        registerHooks(hooks: { resolve(specifier: string, context: unknown,
            next: (specifier: string, context: unknown) => unknown): unknown }): unknown;
    };
    const fixtures = new Map([
        ["vscode", "EditorApi"],
        ["./WorkbenchSelection", "WorkbenchControls"],
        ["vscode-languageclient/node", "LanguageClientExports"],
    ]);
    registerHooks({
        resolve(specifier, context, next) {
            const fixture = fixtures.get(specifier);
            return fixture
                ? { url: pathToFileURL(join(__dirname, `${fixture}.js`)).href, shortCircuit: true }
                : next(specifier, context);
        },
    });
}
