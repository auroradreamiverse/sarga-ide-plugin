import { strict as assert } from "node:assert";
import { readFileSync, realpathSync } from "node:fs";
import { createRequire } from "node:module";
import { join, sep } from "node:path";
import { pathToFileURL } from "node:url";
import { registerEditorHost } from "./local/registerEditorHost";

const directory = process.argv[2];
assert.ok(directory, "Supply the staged or installed extension directory.");
const root = realpathSync(directory);
const manifestFile = join(root, "package.json");
const manifest = JSON.parse(readFileSync(manifestFile, "utf8")) as { main: string };
const load = createRequire(manifestFile);
const allowed = pathToFileURL(root + sep).href;
assert.ok(pathToFileURL(load.resolve("vscode-languageclient/node")).href.startsWith(allowed),
    "The packaged language client must resolve inside the extension.");

registerEditorHost();
const editorProvided = new Set(["vscode", "vscode-languageclient/node"]);
type ResolveContext = { parentURL?: string };
type ResolveResult = { url: string };
type Resolve = (specifier: string, context: ResolveContext) => ResolveResult;
const { registerHooks } = require("node:module") as {
    registerHooks(hooks: { resolve(specifier: string, context: ResolveContext, next: Resolve): ResolveResult }): unknown;
};
registerHooks({
    resolve(specifier, context, next) {
        const resolution = next(specifier, context);
        // Do not let the staging directory inherit the checkout's development dependencies.
        if (context.parentURL?.startsWith(allowed) && resolution.url.startsWith("file:") && !editorProvided.has(specifier)) {
            assert.ok(resolution.url.startsWith(allowed), `Packaged import ${specifier} resolved outside the extension.`);
        }
        return resolution;
    },
});
const entry: unknown = load(manifest.main);
assert.ok(entry && typeof entry === "object" && "activate" in entry && typeof entry.activate === "function",
    "The packaged extension entry point must load and export activate.");
console.log("Loaded the packaged VS Code activation entry point with production dependencies.");
