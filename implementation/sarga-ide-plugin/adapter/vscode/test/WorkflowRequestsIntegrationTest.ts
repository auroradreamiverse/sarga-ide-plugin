import { strict as assert } from "node:assert";
import { execFile, spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { once } from "node:events";
import { access, cp, mkdir, mkdtemp, readFile, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join, sep } from "node:path";
import { after, before, test } from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import { promisify } from "node:util";
import type * as vscode from "vscode";
import { CancellationToken, CancellationTokenSource, createMessageConnection, type MessageConnection } from "vscode-jsonrpc/node";
import { URI } from "vscode-uri";
import type { CallHierarchyIncomingCall, CallHierarchyItem, Position, Range, WorkspaceEdit } from "vscode-languageclient/node";
import type { ActionContextResult, ActionContextSelection, ActionSource, PreparedActionContext, SourceEditContext, SourceEditSelection } from "../src/ActionContextProtocol";
import type { PresentationWorkspaceSnapshot } from "../src/CreativeProtocol";
import type { BuildHierarchy, BuildItemReview, BuildItemReviewQuery } from "../src/BuildHierarchyProtocol";
import type { BuildMeasurementSet } from "../src/BuildMeasurementProtocol";
import { ProjectTreeInventory } from "../src/ProjectTreeInventory";
import { pinRunSource, runEntries, sourceDigest } from "../src/RunEntrySelections";
import type { ActionGrant, BuildAction, BuildOutput, BuildRequest, Diagnostic, ProjectSnapshot, ScaffoldProjectCatalogue, TargetRef, WorkspaceInventoryChange } from "../src/SargaProtocol";
import { requestWorkflow } from "../src/WorkflowRequests";
import { javaFixture, memberFixture, moveDestinationFixture, peerFixture, refactorFixture, reviewFixture } from "./AuthoringFixtures";
import { assertDialog, assertWorkbenchNotification, chooseDialogButton, chooseQuickPickItem, fillInputBox, until } from "./local/EditorPrompts";
import { registerEditorHost } from "./local/registerEditorHost";

let sandbox: string;
let kotlin: string;
let java: string;
let server: ChildProcessWithoutNullStreams;
let connection: MessageConnection;
const ignoreDiagnostics = () => undefined;
const courseFixture = process.env.SARGA_LSP_V9_COURSE_PROJECT;
const installedSdk = process.env.SARGA_SDK_EXECUTABLE;
const execute = promisify(execFile);

before(async () => {
    const libraries = process.env.SARGA_TEST_LSP_LIB;
    assert.ok(libraries, "Run the Gradle integrationTest task to prepare the local language server.");
    sandbox = await realpath(await mkdtemp(join(tmpdir(), "sarga-vscode-protocol-")));
    [kotlin, java] = await Promise.all([project("Kotlin Studio", "kotlin"), project("Java Tools", "java")]);
    const executable = process.platform === "win32" ? "java.exe" : "java";
    const launcher = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin", executable) : executable;
    const env = { ...process.env };
    if (env.SARGA_TEST_IDE_PATH) {
        env.PATH = env.SARGA_TEST_IDE_PATH;
        delete env.SARGA_HOME;
    }
    server = spawn(launcher, ["-Djava.awt.headless=true", "-cp", join(libraries, "*"),
        "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain", "--stdio"], { env });
    server.stderr.on("data", chunk => process.stderr.write(chunk));
    await once(server, "spawn");
    connection = createMessageConnection(server.stdout, server.stdin);
    connection.listen();
    const capabilities = await connection.sendRequest<{ capabilities: { experimental: { sargaWorkflowVersion: number } } }>(
        "initialize", { processId: process.pid, capabilities: { workspace: { workspaceEdit: { documentChanges: true } } }, workspaceFolders: [] });
    assert.equal(capabilities.capabilities.experimental.sargaWorkflowVersion, 1);
    await connection.sendNotification("initialized", {});
});

after(async () => {
    try {
        if (server?.exitCode === null && server.signalCode === null) {
            const exited = once(server, "close");
            const deadline = setTimeout(() => server.kill("SIGKILL"), 3000);
            try {
                if (connection) {
                    await connection.sendRequest("shutdown");
                    await connection.sendNotification("exit");
                }
            } finally {
                server.stdin.end();
                await exited;
                clearTimeout(deadline);
            }
        }
    } finally {
        connection?.dispose();
        if (sandbox) await rm(sandbox, { recursive: true, force: true });
    }
});

test("reviews and saves authored tool bounds and switches to Gradle-owned tools", async () => {
    registerEditorHost();
    const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
    const { assertWebview } = require("./local/EditorWebviews") as typeof import("./local/EditorWebviews");
    const { VsCodeSettings } = require("../src/VsCodeSettings") as typeof import("../src/VsCodeSettings");
    const { ReadOnlyViews } = require("../src/ReadOnlyViews") as typeof import("../src/ReadOnlyViews");
    const [studio, game] = await Promise.all([project("Authored Tools", "kotlin"), project("Gradle Tools", "java")]);
    const file = join(studio, "sarga.run.json");
    await writeFile(file, '{"operations":[],"tools":[{"toolId":"blender","minVersion":"5.2.3","maxVersion":"5.2.3"}]}');
    await mkdir(join(game, "build", "sarga"), { recursive: true });
    await writeFile(join(game, "build.gradle.kts"), "plugins {}\n");
    await writeFile(join(game, "build", "sarga", "run-graph.json"), JSON.stringify({
        schemaVersion: 1, build: {}, run: { tools: [{ toolId: "unreal", minVersion: "5.8.4", maxVersion: "5.8.4" }] },
    }));
    editor.resetEditor(URI.file(studio));
    const open = (path: string) => requestWorkflow<ProjectSnapshot>(connection, "sarga/project/open",
        { root: uri(path) }, ignoreDiagnostics);
    const [left, right] = await Promise.all([open(studio), open(game)]);
    const read = <T>(method: string, input: unknown): Promise<T> =>
        requestWorkflow<T>(connection, method, input, ignoreDiagnostics);
    const views = new ReadOnlyViews();
    const settings = new VsCodeSettings(views, { read });
    try {
        settings.open(left);
        await assertWebview("", "Sarga Settings", `(() => {
            const tools = [...document.querySelectorAll("nav button")].find(node => node.textContent === "Tools");
            if (!tools) return false;
            tools.click();
            return true;
        })()`);
        await assertWebview("", "Sarga Settings", `(() => {
            const form = document.querySelector("#tool-settings");
            if (!form) return false;
            if (form.elements.namedItem("maximum").value !== "5.2.3") return false;
            form.elements.namedItem("maximum").value = "5.3.0";
            form.requestSubmit();
            return true;
        })()`);
        await chooseDialogButton("", "Apply Sarga tool settings?", "Apply");
        await until(() => editor.workspace.textDocuments.some(doc =>
            doc.uri.fsPath === file && !doc.isDirty && doc.getText().includes('"5.3.0"')) || undefined, "Saved tool settings");
        const saved = JSON.parse(await readFile(file, "utf8"));
        assert.deepEqual(saved.operations, []);
        assert.equal(saved.tools[0].maxVersion, "5.3.0");
        settings.select(right);
        await assertWebview("", "Sarga Settings", `document.querySelector("input[name=maximum]")?.value === "5.8.4" &&
            !document.querySelector("#tool-settings button[type=submit]")`);
    } finally { views.dispose(); }
});

test("reads the bundled project types without opening any SDK workspace", async () => {
    const catalogue = await requestWorkflow<ScaffoldProjectCatalogue>(
        connection, "sarga/project/types", undefined, ignoreDiagnostics,
    );
    assert.match(catalogue.revision, /^[a-f0-9]{64}$/u);
    assert.deepEqual(catalogue.projectTypes.map(type => [type.label, type.layouts.map(layout => layout.label)]), [
        ["Animation", ["Film production", "Product animation"]],
        ["Game", ["Game"]],
    ]);
    const game = catalogue.projectTypes[1].layouts[0];
    assert.deepEqual(game.dialects, ["kotlin", "java"]);
    assert.equal(game.folderFields[0].id, "assemblies");
    assert.equal(game.profiles[0].id, "unreal-desktop");

    registerEditorHost();
    const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
    const { webviewTabs } = require("./local/EditorWebviews") as typeof import("./local/EditorWebviews");
    const { useLanguageConnection } = require("./local/LanguageClientExports") as typeof import("./local/LanguageClientExports");
    const plugin = require("../src/extension") as typeof import("../src/extension");
    const folder = URI.file(sandbox);
    const context = {
        extensionUri: URI.file(process.cwd()),
        workspaceState: { get: (_name: string, value: unknown) => value, update: async () => {} },
        asAbsolutePath: (path: string) => join(process.cwd(), path),
    } as unknown as Parameters<typeof plugin.activate>[0];
    editor.resetEditor(folder);
    useLanguageConnection(connection);
    try {
        await plugin.activate(context);
        await connection.sendNotification("workspace/didChangeWorkspaceFolders", {
            event: { added: [{ uri: uri(sandbox), name: "Scaffold fixture" }], removed: [] },
        });
        const sidebar = editor.openSidebar("sarga.projects");
        assert.ok(sidebar);
        for (const command of ["sarga.newProject", "sarga.newModule", "sarga.newSubmodule"]) {
            assert.equal(editor.registeredCommand(command), false);
        }
        await editor.commands.executeCommand("sarga.newProjectForm");
        const form = webviewTabs().find(panel => panel.label === "New Sarga Project");
        assert.ok(form);
        assert.equal(form.evaluate(`Array.from(document.querySelector("#type").options, option => option.textContent).join(",")`),
            "Animation,Game");
        assert.equal(form.evaluate(`Array.from(document.querySelector("#layout").options, option => option.textContent).join(",")`),
            "Film production,Product animation");
        assert.equal(form.evaluate(`(() => {
            const type = document.querySelector("#type");
            type.value = "game";
            type.dispatchEvent(new Event("change"));
            return document.querySelector("#layout-field").hidden && document.querySelector("#layout").value === "game";
        })()`), true);
        form.evaluate(`(() => {
            document.querySelector("#name").value = "Beacon Course";
            const assemblies = document.querySelector('[data-field="assemblies"]');
            assemblies.value = "levels";
            assemblies.dispatchEvent(new Event("input", { bubbles: true }));
            document.querySelector("#details").dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
        })()`);
        await until(() => form.evaluate(`!document.querySelector("#review-panel").hidden &&
            document.querySelector("#changes").textContent.includes(":levels:course:main")`) ? true : undefined,
        "review uses the custom owner path");
        assert.match(String(form.evaluate('document.querySelector("#destination").textContent')), /Beacon Course$/u);
        await assert.rejects(access(join(sandbox, "Beacon Course")), { code: "ENOENT" });
        form.evaluate(`(() => {
            document.querySelector("#back").click();
            const type = document.querySelector("#type");
            type.value = "animation";
            type.dispatchEvent(new Event("change", { bubbles: true }));
            type.value = "game";
            type.dispatchEvent(new Event("change", { bubbles: true }));
        })()`);
        assert.equal(form.evaluate(`document.querySelector('[data-field="assemblies"]').value`), "levels");
        assert.equal(form.evaluate(`document.querySelector("#review-tab").disabled`), true);

        form.evaluate(`document.querySelector("#details").dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }))`);
        await until(() => form.evaluate(`!document.querySelector("#create").disabled`) ? true : undefined, "fresh creation review");
        const destination = join(sandbox, "Beacon Course");
        await mkdir(destination);
        await writeFile(join(destination, "authored.txt"), "preserve my work");
        form.evaluate(`document.querySelector("#create").click()`);
        await until(() => form.evaluate(`document.querySelector("#problem").textContent.includes("already exists")`) ? true : undefined,
            "destination conflict is visible in the form");
        assert.equal(await readFile(join(destination, "authored.txt"), "utf8"), "preserve my work");

        form.evaluate(`(() => {
            const name = document.querySelector("#name");
            name.value = "Beacon Course local";
            name.dispatchEvent(new Event("input", { bubbles: true }));
            document.querySelector("#details").dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
        })()`);
        await until(() => form.evaluate(`!document.querySelector("#create").disabled`) ? true : undefined, "review of the new destination");
        form.evaluate(`document.querySelector("#create").click()`);
        await until(() => form.evaluate(`document.querySelector("#created-status").textContent.includes("Beacon Course local")`) ? true : undefined,
            "local project creation finished");
        const generated = join(sandbox, "Beacon Course local");
        const declarations = JSON.parse(await readFile(join(generated, "sarga.project.json"), "utf8"));
        assert.equal(declarations.dialect, "kotlin");
        assert.ok(declarations.targets.some((target: { id: string }) => target.id === ":levels:course:main"));
        assert.match(await readFile(join(generated, "sarga.ide.yaml"), "utf8"), /projectType: game/u);
        await access(join(generated, "levels", "course", "unreal"));
        await assert.rejects(access(join(generated, ".gradle")), { code: "ENOENT" });
        await connection.sendNotification("workspace/didChangeWatchedFiles", {
            changes: [{ uri: uri(join(generated, "sarga.project.json")), type: 1 }],
        });
        await until(() => sidebar.evaluate(`document.querySelector("#projects").selectedOptions[0]?.value`)
            === uri(generated) ? true : undefined, "new project is selected when the existing watcher discovers it");
    } finally {
        await plugin.deactivate();
        useLanguageConnection(undefined);
        editor.resetEditor(folder);
        await connection.sendNotification("workspace/didChangeWorkspaceFolders", {
            event: { added: [], removed: [{ uri: uri(sandbox), name: "Scaffold fixture" }] },
        });
    }
});

test("reviews and creates a module under the selected project parent and reveals it from the workspace watcher", async () => {
    const chosen = join(sandbox, "Beacon Java Game");
    const parent = join(chosen, "worlds", "course");
    await mkdir(parent, { recursive: true });
    const declaration = JSON.stringify({
        schemaVersion: 1, dialect: "java",
        projects: [{ projectPath: ":", directory: "" }, { projectPath: ":worlds:course", directory: "worlds/course" }],
        targets: [],
    });
    await writeFile(join(chosen, "sarga.project.json"), declaration);
    await writeFile(join(chosen, "gradle.properties"), "sarga.dialect=java\n");
    const settings = 'rootProject.name = "Beacon"\ninclude(":worlds:course")\n';
    await writeFile(join(chosen, "settings.gradle.kts"), settings);
    await writeFile(join(chosen, "sarga.ide.yaml"), "schemaVersion: 1\nprojectType: game\nlayout: game\nlayoutRevision: 1\n");
    registerEditorHost();
    const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
    const { webviewTabs } = require("./local/EditorWebviews") as typeof import("./local/EditorWebviews");
    const { useLanguageConnection } = require("./local/LanguageClientExports") as typeof import("./local/LanguageClientExports");
    const plugin = require("../src/extension") as typeof import("../src/extension");
    const folder = URI.file(sandbox);
    const context = {
        extensionUri: URI.file(process.cwd()),
        workspaceState: { get: (_name: string, value: unknown) => value, update: async () => {} },
        asAbsolutePath: (path: string) => join(process.cwd(), path),
    } as unknown as Parameters<typeof plugin.activate>[0];
    editor.resetEditor(folder);
    useLanguageConnection(connection);
    const registered = { uri: uri(sandbox), name: "Module fixture" };
    try {
        await plugin.activate(context);
        const sidebar = editor.openSidebar("sarga.projects");
        assert.ok(sidebar);
        await connection.sendNotification("workspace/didChangeWorkspaceFolders", { event: { added: [registered], removed: [] } });
        await open(kotlin);
        await open(chosen);
        await until(() => sidebar.evaluate(`Array.from(document.querySelector("#projects").options)
            .some(option => option.value === ${JSON.stringify(uri(chosen))})`) ? true : undefined, "game project choice");
        sidebar.evaluate(`(() => {
            const picker = document.querySelector("#projects");
            picker.value = ${JSON.stringify(uri(chosen))};
            picker.dispatchEvent(new Event("change", { bubbles: true }));
        })()`);
        await until(() => sidebar.evaluate(`!document.querySelector("#new-module").disabled &&
            document.querySelector("#projects").value === ${JSON.stringify(uri(chosen))}`) ? true : undefined, "game module action");
        sidebar.evaluate(`document.querySelector("#new-module").click()`);
        const form = await until(() => webviewTabs().find(panel => panel.label === "New Sarga Module"), "module form");
        assert.equal(form.evaluate(`document.querySelector("#project-label").textContent`), "Beacon Java Game · Java");
        assert.equal(form.evaluate(`document.querySelector("#module-dialect").textContent`), "Java · inherited from project");
        assert.equal(form.evaluate(`Array.from(document.querySelector("#module-parent").options, option => option.value).join(",")`),
            ":,:worlds:course");
        assert.equal(form.evaluate(`Array.from(document.querySelector("#module-layout").options)
            .some(option => option.value === "content-assembly")`), true);
        form.evaluate(`(() => {
            const input = document.querySelector("#module-name");
            const picker = document.querySelector("#module-parent");
            input.value = "gameplay";
            input.dispatchEvent(new Event("input"));
            picker.value = ":worlds:course";
            picker.dispatchEvent(new Event("change"));
        })()`);
        assert.equal(form.evaluate(`document.querySelector("#module-destination").value`), "worlds/course/gameplay");
        form.evaluate(`document.querySelector("#review-files").click()`);
        await until(() => form.evaluate(`!document.querySelector("#module-review").hidden`) ? true : undefined, "module file review");
        assert.equal(form.evaluate(`document.querySelector("#review-gradle-path").textContent`), ":worlds:course:gameplay");
        assert.ok(String(form.evaluate(`document.querySelector("#module-changes").textContent`)).includes("worlds/course/gameplay/build.gradle.kts"));
        assert.match(String(form.evaluate(`Array.from(document.querySelectorAll("#module-changes tr"))
            .find(row => row.textContent.includes("sarga.project.json")).title`)), /Before sha256 [a-f0-9]{64}\s+After sha256 [a-f0-9]{64}/u);
        form.evaluate(`document.querySelector("#review-back").click()`);
        await mkdir(join(parent, "occupied"));
        form.evaluate(`(() => {
            const input = document.querySelector("#module-name");
            input.value = "occupied";
            input.dispatchEvent(new Event("input"));
            document.querySelector("#review-files").click();
        })()`);
        await until(() => form.evaluate(`document.querySelector("#module-error").textContent.includes("already exists")`)
            ? true : undefined, "occupied module destination is reported on Details");
        form.evaluate(`document.querySelector("#cancel").click()`);
        await until(() => !webviewTabs().some(panel => panel.label === "New Sarga Module") ? true : undefined, "module form closes");
        assert.equal(await readFile(join(chosen, "sarga.project.json"), "utf8"), declaration);
        assert.equal(await readFile(join(chosen, "settings.gradle.kts"), "utf8"), settings);
        await assert.rejects(access(join(parent, "gameplay")), { code: "ENOENT" });

        sidebar.evaluate(`document.querySelector("#new-module").click()`);
        const approved = await until(() => webviewTabs().find(panel => panel.label === "New Sarga Module"), "new module retry");
        approved.evaluate(`(() => {
            const input = document.querySelector("#module-name");
            const picker = document.querySelector("#module-parent");
            input.value = "gameplay";
            input.dispatchEvent(new Event("input"));
            picker.value = ":worlds:course";
            picker.dispatchEvent(new Event("change"));
            document.querySelector("#review-files").click();
        })()`);
        await until(() => approved.evaluate(`!document.querySelector("#create-module").disabled`) ? true : undefined, "module approval");
        approved.evaluate(`document.querySelector("#create-module").click()`);
        await until(() => !webviewTabs().some(panel => panel.label === "New Sarga Module") ? true : undefined, "module creation completes");
        assert.match(await readFile(join(chosen, "settings.gradle.kts"), "utf8"), /include\(":worlds:course:gameplay"\)/u);
        assert.equal(await readFile(join(parent, "gameplay", "build.gradle.kts"), "utf8"), "plugins { base }\n");
        assert.equal(JSON.parse(await readFile(join(chosen, "sarga.project.json"), "utf8")).projects.at(-1).directory,
            "worlds/course/gameplay");
        await connection.sendNotification("workspace/didChangeWatchedFiles", {
            changes: [{ uri: uri(join(chosen, "sarga.project.json")), type: 2 }],
        });
        await until(() => sidebar.evaluate(`(() => {
            const item = document.querySelector('[aria-selected="true"]');
            return item?.textContent.includes(":worlds:course:gameplay") &&
                item.parentElement.parentElement.previousElementSibling?.textContent.includes(":worlds:course");
        })()`) ? true : undefined, "watched module is selected under its declared parent");
    } finally {
        await plugin.deactivate();
        useLanguageConnection(undefined);
        editor.resetEditor(folder);
        await connection.sendNotification("workspace/didChangeWorkspaceFolders", { event: { added: [], removed: [registered] } });
    }
});

test("navigates LotusRing pipeline, assembly and component relations with Band measurement variants", async () => {
    const root = await project("Lotus Ring Hierarchy", "kotlin");
    const bandSource = join(root, "ring/components/band/src/main/sarga/artwork/lotus/models/band/RingBand.sarga");
    const bandCode = "package artwork.lotus.models.band\n\nclass RingBand\n";
    await mkdir(dirname(bandSource), { recursive: true });
    await writeFile(bandSource, bandCode);
    await writeFile(join(root, "sarga.project.json"), JSON.stringify({
        schemaVersion: 1, dialect: "kotlin",
        projects: [{ projectPath: ":", directory: "" }, { projectPath: ":ring:components:band", directory: "ring/components/band" }],
        targets: [{ id: ":ring:components:band:main", kind: "LIBRARY",
            providerClass: "artwork.lotus.models.band.RingBand",
            libraryCoordinate: { group: "artwork.lotus", module: "lotus-ring-components-band-kotlin", version: "1.0.0" },
            sourceRoots: [{ id: "main", sargaRoot: "src/main/sarga", kotlinRoot: "src/main/kotlin" }] }],
    }));
    const measurementRoot = "ring/components/band/src/main/resources/measurement-sets";
    const bandInput = (variant: string) => `${measurementRoot}/${variant}/shank-geometry/ring-band-measurements.json`;
    for (const [variant, width] of [["ring-band", 18.2], ["alternate-band", 19.5]] as const) {
        const input = join(root, bandInput(variant));
        await mkdir(dirname(input), { recursive: true });
        await writeFile(input, JSON.stringify({
            schema_version: 1, measurement_id: "production", component: { id: "lotus-ring-band", version: "1.0.0" },
            values: { parameters: { band: { inner_opening: { width_mm: width }, outer_envelope: { width_mm: 21.5 } } } },
        }));
    }
    const registrations = {
        pipelines: [{ id: ":lotus-m1-ring", source: "lotus-m1-ring.yaml" }],
        operations: [
            { role: "assembly", class: "artwork.lotus.assembly.LotusRingAssembly",
                declaration: { task: ":lotus-ring-assembly-direct", modelTarget: ":ring:assemblies:complete-ring:main" } },
            { role: "component", class: "artwork.lotus.models.band.RingBand",
                declaration: { task: ":band", modelTarget: ":ring:components:band:main" }, planInputs: [bandInput("ring-band")] },
        ],
    };
    await writeFile(join(root, "sarga.run.json"), JSON.stringify(registrations));
    await writeFile(join(root, "lotus-m1-ring.yaml"),
        "pipeline: lotus-m1-ring\nsteps:\n  - id: band\n    component: band\n" +
        "    outputs: {component: {path: build/results/band.blend}}\n" +
        "  - id: assembly\n    assembly: lotus-ring-assembly-direct\n" +
        "    inputs: {band: {step: band, output: component}}\n");
    registerEditorHost();
    const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
    const { webviewTabs } = require("./local/EditorWebviews") as typeof import("./local/EditorWebviews");
    const { useLanguageConnection } = require("./local/LanguageClientExports") as typeof import("./local/LanguageClientExports");
    const plugin = require("../src/extension") as typeof import("../src/extension");
    const folder = URI.file(root);
    const context = {
        extensionUri: URI.file(process.cwd()),
        workspaceState: { get: (_name: string, value: unknown) => value, update: async () => {} },
        asAbsolutePath: (path: string) => join(process.cwd(), path),
    } as unknown as Parameters<typeof plugin.activate>[0];
    const registered = { uri: uri(root), name: "Lotus Ring Hierarchy" };
    editor.resetEditor(folder);
    useLanguageConnection(connection);
    try {
        await plugin.activate(context);
        const sidebar = editor.openSidebar("sarga.projects");
        assert.ok(sidebar);
        await connection.sendNotification("workspace/didChangeWorkspaceFolders", { event: { added: [registered], removed: [] } });
        const snapshot = await open(root);
        const graph = await requestWorkflow<import("../src/BuildHierarchyProtocol").BuildHierarchy>(connection,
            "sarga/project/buildHierarchy", snapshot.workspace, ignoreDiagnostics);
        const { BuildHierarchyKind } = require("../src/BuildHierarchyProtocol") as typeof import("../src/BuildHierarchyProtocol");
        assert.equal(graph.items.find(item => item.selector === ":lotus-m1-ring")?.kind, BuildHierarchyKind.Pipeline);
        if (installedSdk) {
            assert.ok(snapshot.targets.some(target => target.ref.module === ":ring:components:band"),
                JSON.stringify(snapshot.problems));
            const authored = await requestWorkflow<import("../src/ActionContextProtocol").SourceSpan>(connection,
                "sarga/project/buildItemSource", { workspace: snapshot.workspace, itemId: "operation::band" }, ignoreDiagnostics);
            assert.equal(authored.uri, pathToFileURL(bandSource).href);
            assert.ok(bandCode.slice(authored.range.start, authored.range.end).includes("RingBand"));
        }
        if (installedSdk) {
            const owner = snapshot.targets.find(target => target.ref.module === ":ring:components:band");
            const pipeline = graph.items.find(item => item.selector === ":lotus-m1-ring");
            assert.ok(owner && pipeline);
            const declaredInput = bandInput("ring-band");
            const measured = await requestWorkflow<BuildMeasurementSet>(connection, "sarga/project/measurements",
                { workspace: snapshot.workspace, itemSelector: ":band", input: declaredInput }, ignoreDiagnostics);
            const alternate = measured.variants.find(variant => variant.label === "alternate-band")?.binding;
            assert.ok(alternate);
            const runReview: BuildItemReviewQuery = {
                target: owner.ref, itemId: "operation::band", measurements: [alternate],
                runScope: { pipelineId: pipeline.id, stageId: "band" },
            };
            const review = await requestWorkflow<BuildItemReview>(connection, "sarga/run/reviewItem", runReview, ignoreDiagnostics);
            assert.equal(review.placement?.stage.id, "band");
            assert.equal(review.placement?.pipeline.selector, ":lotus-m1-ring");
            assert.match(review.placement?.source.contentDigest ?? "", /^[a-f0-9]{64}$/u);
            assert.deepEqual(review.measurements, [alternate]);
            assert.equal(review.publicRun, false);
            assert.equal(review.refreshScope, undefined);
            const component = await requestWorkflow<BuildItemReview>(connection, "sarga/run/reviewItem", {
                target: owner.ref, itemId: "operation::band", measurements: [], runScope: {},
            }, ignoreDiagnostics);
            assert.equal(component.publicRun, true);
            assert.equal(component.refreshScope, pathToFileURL(root + "/").href);
            const warm = { workspace: snapshot.workspace, action: "run.authored", trusted: true,
                selectionFingerprint: component.fingerprint, confirmation: "Approved Warm authored Band run." };
            await assert.rejects(operation("sarga/run/authored", {
                review: component, grant: warm, refreshScope: component.refreshScope,
            }), /run\.unapproved/u);
            const differentProject = pathToFileURL(dirname(root) + "/").href;
            const forged = { ...warm, selectionFingerprint: createHash("sha256")
                .update([component.fingerprint, "cold", differentProject].join("\u0000")).digest("hex") };
            await assert.rejects(operation("sarga/run/authored", {
                review: component, grant: forged, refreshScope: differentProject,
            }), /run\.refresh-scope/u);
            assert.equal(review.diagnostics[0]?.code, "build.measurement-override-unavailable");
            await assert.rejects(operation("sarga/pipelines/run", {
                target: owner.ref,
                pipeline: { target: owner.ref, uri: review.placement!.source.uri, format: "yaml",
                    identity: review.placement!.source.contentDigest },
                inputs: [], itemReview: review, stageId: "assembly",
            }), /run\.item-selection/u);
            await assert.rejects(requestWorkflow(connection, "sarga/run/reviewItem", {
                ...runReview, runScope: { pipelineId: pipeline.id, stageId: "assembly" },
            }, ignoreDiagnostics), /no longer uses this producer/u);
            await assert.rejects(operation("sarga/build/start", {
                target: owner.ref, action: "compile", variant: owner.ref.target, role: "client", platform: "jvm", architecture: "any",
                itemReview: review,
                grant: { workspace: snapshot.workspace, action: "compile", trusted: true, selectionFingerprint: review.fingerprint,
                    confirmation: "The Run review cannot authorize compilation." },
            }), /build\.item-stale/u);
        }
        const row = (label: string) => `Array.from(document.querySelectorAll(".tree-row"))
            .find(item => item.querySelector(".summary")?.textContent === ${JSON.stringify(label)})`;
        const expand = async (label: string) => {
            await until(() => sidebar.evaluate(`!!(${row(label)})`) ? true : undefined, label);
            sidebar.evaluate(`(${row(label)}).querySelector(".disclosure").click()`);
        };
        await expand("Pipelines");
        await expand("lotus-m1-ring");
        await expand("assembly");
        await until(() => sidebar.evaluate(`!!(${row("band")})`) ? true : undefined, "Band component");
        const menu = sidebar.evaluate(`JSON.parse((${row("band")}).dataset.vscodeContext)`) as Record<string, unknown>;
        assert.equal(menu["sargaItem.open"], true);
        assert.equal(menu["sargaItem.source"], true);
        assert.equal("sargaActionable" in menu, false);
        assert.equal(menu["sargaItem.tests"], undefined);
        await editor.commands.executeCommand("sarga.projectItem.open", menu);
        const detail = await until(() => webviewTabs().find(panel => panel.label === "band"), "Band details");
        assert.equal(detail.evaluate(`document.querySelector("h1").textContent`), "band");
        assert.equal(detail.evaluate(`Array.from(document.querySelectorAll("button")).some(button =>
            button.textContent === "lotus-ring-assembly-direct")`), true);
        detail.evaluate(`Array.from(document.querySelectorAll("button"))
            .find(button => button.textContent === "lotus-ring-assembly-direct").click()`);
        await until(() => detail.evaluate(`document.querySelector("h1").textContent === "lotus-ring-assembly-direct"`)
            ? true : undefined, "assembly consumer details");
        assert.equal(detail.evaluate(`Array.from(document.querySelectorAll("button")).some(button => button.textContent === "band")`), true);
        detail.evaluate(`Array.from(document.querySelectorAll("button")).find(button => button.textContent === "band").click()`);
        detail.evaluate(`document.querySelector("button[data-measurement]").click()`);
        const measured = await until(() => webviewTabs().find(panel => panel.label === "Shank geometry"), "shank measurements");
        assert.equal(measured.evaluate(`document.querySelector("#heading").textContent`), "Inner opening");
        assert.match(String(measured.evaluate(`document.querySelector("#values").textContent`)), /18\.2 mm/u);
        assert.equal(measured.evaluate(`document.querySelector("#position").textContent`), "1 of 2");
        measured.evaluate(`document.querySelector("#next").click()`);
        assert.equal(measured.evaluate(`document.querySelector("#heading").textContent`), "Outer envelope");
        measured.evaluate(`(() => {
            const variants = document.querySelector("#variant");
            variants.selectedIndex = 1;
            variants.dispatchEvent(new Event("change"));
        })()`);
        assert.match(String(measured.evaluate(`document.querySelector("#values").textContent`)), /19\.5 mm/u);
        await expand("band");
        await until(() => sidebar.evaluate(`!!(${row("shank-geometry")})`) ? true : undefined, "Band measurement scope");
        sidebar.evaluate(`(${row("shank-geometry")}).click()`);
        const reopened = await until(() => webviewTabs().find(panel => panel !== measured && panel.label === "Shank geometry"), "reopened measurement");
        assert.equal(reopened.evaluate(`document.querySelector("#variant").selectedOptions[0].textContent`), "alternate-band");
        const measurementRow = row("shank-geometry");
        const sourceMenu = sidebar.evaluate(`JSON.parse((${measurementRow}).dataset.vscodeContext)`);
        await editor.commands.executeCommand("sarga.projectItem.source", sourceMenu);
        const exactInput = pathToFileURL(join(root, bandInput("alternate-band"))).href;
        assert.equal(editor.explorerSelections.at(-1)?.toString(), exactInput);
        assert.equal(editor.window.activeTextEditor?.document.uri.toString(), exactInput);
        assert.equal(sidebar.evaluate(`(${measurementRow}).getAttribute("aria-selected")`), "true");
        if (installedSdk) {
            assert.equal(menu["sargaItem.build"], true);
            await editor.commands.executeCommand("sarga.projectItem.build", menu);
            const view = await until(() => webviewTabs().find(panel => panel.label === "Sarga Run"), "selected measurement review");
            assert.match(String(view.evaluate('document.querySelector("article").textContent')),
                /alternate-band.*ring-band-measurements\.json/u);
            assert.equal(view.evaluate('document.querySelector("select").value'), "warm");
            assert.equal(view.evaluate('document.querySelector("button[data-action=build]").disabled'), true);
            view.evaluate(`(() => {
                const cache = document.querySelector("#cache");
                cache.value = "cold";
                cache.dispatchEvent(new Event("change", { bubbles: true }));
            })()`);
            assert.equal(view.evaluate('document.querySelector("#cache").value'), "cold");
            assert.match(String(view.evaluate('document.body.textContent')), /Refresh project.*Lotus%20Ring%20Hierarchy/u);
            await editor.commands.executeCommand("sarga.projectItem.run", menu);
            const run = await until(() => webviewTabs().find(panel => panel.label === "Sarga Run" &&
                panel.evaluate('document.querySelector("h1")?.textContent === "Run"')), "scoped Run review");
            assert.match(String(run.evaluate('document.body.textContent')), /lotus-m1-ring › band/u);
            assert.match(String(run.evaluate('document.body.textContent')), /alternate-band/u);
            assert.equal(run.evaluate('document.querySelector("select[data-cache]").value'), "warm");
            assert.equal(run.evaluate('document.querySelector("select[data-cache]").disabled'), true);
            assert.equal(run.evaluate('document.querySelector("button[data-action=run]").disabled'), true);
            run.evaluate(`(() => {
                const variants = document.querySelector("select[data-input]");
                variants.selectedIndex = 0;
                variants.dispatchEvent(new Event("change", { bubbles: true }));
            })()`);
            await until(() => run.evaluate('!document.querySelector("button[data-action=run]").disabled') ? true : undefined,
                "the declared measurement becomes runnable again");
        }
    } finally {
        await plugin.deactivate();
        useLanguageConnection(undefined);
        editor.resetEditor(folder);
        await connection.sendNotification("workspace/didChangeWorkspaceFolders", { event: { added: [], removed: [registered] } });
    }
});

const lotusBuildFixture = process.env.SARGA_IDE_LOTUS_BUILD_FIXTURE;

test("builds reviewed LotusRing plans with Warm and approved Cold and rejects stale or out-of-scope requests", {
    skip: !installedSdk || !lotusBuildFixture, timeout: 240_000,
}, async () => {
    const root = join(sandbox, "Lotus Ring Build");
    await cp(lotusBuildFixture!, root, { recursive: true, filter: source => !/(^|[\\/])(?:build|\.git|\.gradle|\.sarga)$/u.test(source) });
    const snapshot = await open(root);
    const graph = await requestWorkflow<BuildHierarchy>(connection, "sarga/project/buildHierarchy",
        snapshot.workspace, ignoreDiagnostics);
    const band = await reviewedRequest(":band");
    assert.equal(band.itemReview.measurements.length, 1);
    const measurement = fileURLToPath(band.itemReview.measurements[0].variant);
    const contents = await readFile(measurement);
    await writeFile(measurement, Buffer.concat([contents, Buffer.from("\n")]));
    try {
        await assert.rejects(operation("sarga/build/start", band), /build\.item-stale/u);
    } finally {
        await writeFile(measurement, contents);
    }
    await assertPlan(band);
    await assertPlan(await reviewedRequest(":lotus-m1-studio-assets"));

    const scope = band.itemReview.refreshScope;
    assert.equal(scope, uri(root));
    assert.ok(scope);
    await assert.rejects(operation("sarga/build/start", { ...band, refreshScope: scope }), /build\.unapproved/u);
    const cold = (refreshScope: string) => ({
        ...band, refreshScope,
        grant: { ...band.grant, selectionFingerprint: createHash("sha256")
            .update([band.itemReview.fingerprint, "cold", refreshScope].join("\u0000")).digest("hex") },
    });
    await assert.rejects(operation("sarga/build/start", cold(uri(dirname(root)))), /build\.cache-scope/u);
    await assertPlan(cold(scope));

    async function reviewedRequest(selector: string): Promise<BuildRequest & { itemReview: BuildItemReview }> {
        const item = graph.items.find(candidate => candidate.selector === selector);
        assert.ok(item, selector);
        const model = snapshot.targets.find(({ ref }) => {
            const id = `${ref.module.replace(/:$/u, "")}:${ref.target}`;
            return item.targetId === id || item.libraryTargets?.includes(id);
        });
        assert.ok(model, JSON.stringify(snapshot.problems));
        const target = model.ref;
        const query: BuildItemReviewQuery = { target, itemId: item.id, measurements: [] };
        const itemReview = await requestWorkflow<BuildItemReview>(connection, "sarga/build/reviewItem", query, ignoreDiagnostics);
        assert.equal(itemReview.item.selector, selector);
        assert.deepEqual(itemReview.diagnostics, []);
        assert.match(itemReview.source.contentDigest ?? "", /^[a-f0-9]{64}$/u);
        return {
            target, itemReview, action: "compile", variant: target.target, role: "client", platform: "jvm", architecture: "any",
            grant: { workspace: target.workspace, action: "compile", trusted: true, selectionFingerprint: itemReview.fingerprint,
                confirmation: "Build this reviewed LotusRing plan" },
        };
    }

    async function assertPlan(request: BuildRequest & { itemReview: BuildItemReview }) {
        const problems = await requestWorkflow<readonly Diagnostic[]>(connection, "sarga/build/validate", request, ignoreDiagnostics);
        assert.deepEqual(problems, []);
        const output = await operation<BuildOutput>("sarga/build/start", request);
        assert.equal(output.request.refreshScope, request.refreshScope);
        const archive = output.primary;
        assert.ok(archive);
        assert.equal(archive.format, "sarga-plan-archive");
        assert.deepEqual(archive.source, request.itemReview.source);
        const path = fileURLToPath(archive.uri);
        assert.equal(archive.identity, createHash("sha256").update(await readFile(path)).digest("hex"));
        const { stdout } = await execute("unzip", ["-p", path, "META-INF/sarga/plans/index.json"]);
        const index = JSON.parse(stdout) as { default: string; entries: readonly { target: string; path: string; sha256: string }[] };
        assert.equal(index.default, request.itemReview.item.selector);
        const entry = index.entries.find(item => item.target === index.default);
        assert.ok(entry);
        const member = await execute("unzip", ["-p", path, entry.path], { encoding: "buffer" });
        assert.equal(createHash("sha256").update(member.stdout).digest("hex"), entry.sha256);
    }
});

test("discovers an independent Presentation workspace and passes its pin diagnostic through the adapter client", async () => {
    const root = join(sandbox, "Standalone Presentation");
    const lockDirectory = join(root, "gradle");
    await mkdir(lockDirectory, { recursive: true });
    const digest = "f".repeat(64);
    await writeFile(join(lockDirectory, "presentation.lock.json"), JSON.stringify({
        schemaVersion: 1, pluginId: "aurora.dreamiverse.sarga.presentation", version: "98.3.0", manifestSha256: digest,
    }));
    const selected = await requestWorkflow<PresentationWorkspaceSnapshot>(
        connection, "sarga/project/openPresentation", { root: uri(root) }, ignoreDiagnostics,
    );
    assert.equal(selected.workspace.root, uri(root));
    assert.deepEqual(selected.installation, { version: "98.3.0", manifestDigest: digest, available: false });
    const actions = await requestWorkflow<ActionContextResult>(connection, "sarga/actions/context",
        { workspace: selected.workspace, subject: { resource: uri(root) } }, ignoreDiagnostics);
    const gallery = actions.actions.find(action => action.id === "storyboard.gallery");
    assert.deepEqual(gallery?.candidates[0]?.workflow?.presentationWorkspace, selected.workspace);
    await assert.rejects(requestWorkflow(connection, "sarga/storyboards/project",
        { workspace: selected.workspace }, ignoreDiagnostics), /PRESENTATION_PIN_NOT_INSTALLED/u);
    await assert.rejects(access(join(root, ".gradle")), { code: "ENOENT" });
});

test("opens Kotlin and Java project folders with a single named request parameter", async () => {
    const a = await open(kotlin);
    const b = await open(java);
    assert.equal(a.workspace.root, uri(kotlin));
    assert.equal(b.workspace.root, uri(java));
    assert.equal(a.dialect, "KOTLIN");
    assert.equal(b.dialect, "JAVA");
    assert.notEqual(a.workspace.id, b.workspace.id);
    for (const root of [kotlin, java]) {
        await assert.rejects(access(join(root, ".gradle")), { code: "ENOENT" });
    }
});

test("uses the selected Java workspace for contextual actions with a cancellation token", async () => {
    const selected = await open(java);
    const cancellation = new CancellationTokenSource();
    try {
        const result = await requestWorkflow<ActionContextResult>(connection, "sarga/actions/context",
            { workspace: selected.workspace, subject: { resource: uri(java) } }, ignoreDiagnostics, cancellation.token);
        assert.deepEqual(result.scope.workspace, selected.workspace);
        assert.equal(result.scope.resource, uri(java));
        assert.ok(!result.actions.some(action => action.id === "project.new"));
        assert.ok(result.actions.some(action => action.id === "project.inspect"));
    } finally {
        cancellation.dispose();
    }
});

test("reports the exact diagnostic for an obsolete project revision", async () => {
    const selected = await open(kotlin);
    const diagnostics: Diagnostic[] = [];
    const obsolete = { ...selected.workspace, revision: selected.workspace.revision + 1 };
    await assert.rejects(requestWorkflow(connection, "sarga/project/current", obsolete,
        reported => diagnostics.push(...reported)), /workspace\.revision: Select the current workspace revision\./u);
    assert.deepEqual(diagnostics.map(item => item.code), ["workspace.revision"]);
    const current = await requestWorkflow<ProjectSnapshot>(connection, "sarga/project/current",
        selected.workspace, ignoreDiagnostics);
    assert.deepEqual(current.workspace, selected.workspace);
});

test("rejects a clicked resource when the editor supplied the other workspace", async () => {
    const activeEditor = await open(kotlin);
    await assert.rejects(requestWorkflow(connection, "sarga/actions/context", {
        workspace: activeEditor.workspace, subject: { resource: uri(java) },
    }, ignoreDiagnostics), /actions\.workspace-stale/u);
    const result = await requestWorkflow<ActionContextResult>(connection, "sarga/actions/context",
        { subject: { resource: uri(java) } }, ignoreDiagnostics);
    assert.equal(result.scope.workspace?.root, uri(java));
    assert.notEqual(result.scope.workspace?.id, activeEditor.workspace.id);
});

test("rejects an ambiguous action request containing both a resource and a source", async () => {
    const selected = await open(java);
    const diagnostics: Diagnostic[] = [];
    await assert.rejects(requestWorkflow(connection, "sarga/actions/context", {
        workspace: selected.workspace,
        subject: {
            resource: uri(java),
            source: { uri: pathToFileURL(join(java, "Arena.sarga")).href, version: 1, range: { start: 0, end: 0 } },
        },
    }, reported => diagnostics.push(...reported)), /actions\.subject: Choose one resource/u);
    assert.deepEqual(diagnostics.map(item => item.code), ["actions.subject"]);
});

test("returns a missing-directory diagnostic without creating the requested folder", async () => {
    const missing = join(sandbox, "Missing Studio");
    await assert.rejects(open(missing), /workspace\.root: Choose an existing local project folder\./u);
    await assert.rejects(access(missing), { code: "ENOENT" });
});

test("refreshes the dialect and prevents actions from using the prior workspace", async () => {
    const before = await open(kotlin);
    const unrelated = await open(java);
    const properties = join(kotlin, "gradle.properties");
    try {
        await writeFile(properties, "sarga.dialect=java\n");
        const after = await open(kotlin);
        assert.equal(after.dialect, "JAVA");
        assert.equal(after.workspace.root, before.workspace.root);
        assert.notDeepEqual(after.workspace, before.workspace);
        await assert.rejects(requestWorkflow(connection, "sarga/actions/context", {
            workspace: before.workspace, subject: { resource: uri(kotlin) },
        }, ignoreDiagnostics), /actions\.workspace-stale/u);
        assert.deepEqual((await open(java)).workspace, unrelated.workspace);
    } finally {
        await writeFile(properties, "sarga.dialect=kotlin\n");
    }
});

test("forwards the exact Course Run and Debug choice and rejects a superseded source", {
    skip: !courseFixture && "Set SARGA_LSP_V9_COURSE_PROJECT to the published Course fixture.",
}, async () => {
    assert.ok(courseFixture);
    const course = join(sandbox, "Course Source Review");
    await mkdir(course);
    for (const entry of ["sarga.build.json", "sarga.project.json", "sarga.run.json", "course-artefacts.yaml", "src", "build/plans"]) {
        await cp(join(courseFixture, entry), join(course, entry), { recursive: true });
    }

    const snapshot = await open(course);
    const target = snapshot.targets.find(item => item.ref.target === "course")?.ref;
    assert.ok(target, "The installed SDK must discover the published Course target.");
    const inventory = new ProjectTreeInventory({
        read: (method, input, cancellation) => requestWorkflow(connection, method, input, ignoreDiagnostics, cancellation),
    });
    const pipeline = await inventory.pipeline(target, ":course-artefacts");
    assert.equal(pipeline?.id, ":course-artefacts");
    assert.ok(pipeline?.ref);
    const file = join(course, "src/main/sarga/example/Course.sarga");
    const text = await readFile(file, "utf8");
    const authoredPoint = text.indexOf("val calls");
    assert.notEqual(authoredPoint, -1);
    const point = authoredPoint + "val ".length;
    const source: ActionSource = { uri: pathToFileURL(file).href, version: 1, range: { start: point, end: point } };
    const selection: ActionContextSelection = { workspace: snapshot.workspace, subject: { source } };
    const catalogue = await requestWorkflow<readonly BuildAction[]>(connection, "sarga/build/actions", target, ignoreDiagnostics);
    const build = catalogue.find(action => action.id === "unreal-package-course");
    assert.ok(build?.inputRevision);

    await sendDocumentChange("textDocument/didOpen", source, {
        textDocument: { uri: source.uri, languageId: "sarga-kotlin", version: source.version, text },
    });
    try {
        const context = await actions(selection);
        const pin = pinRunSource(source.uri, text, source.range);
        for (const mode of ["run", "debug"] as const) {
            const entries = runEntries(context, selection, mode, pin);
            assert.equal(entries.length, 1);
            const [entry] = entries;
            assert.equal(entry.invocation.action.id, `game.${mode}`);
            assert.deepEqual(entry.invocation.selection, selection);
            assert.deepEqual(entry.invocation.candidate?.target, target);
            assert.deepEqual(entry.invocation.candidate?.buildAction, build);
            assert.deepEqual(entry.invocation.candidate?.nativeEntryLocation,
                { uri: source.uri, revision: source.version, range: source.range });
            assert.deepEqual(entry.reference, {
                root: target.workspace.root, module: target.module, target: target.target,
                entry: ":course-play", role: "editor", family: "game", action: build.id, variant: build.variant, source: pin,
                buildEnvironment: { platform: build.platform, architecture: build.architecture, profile: build.profile, toolchain: build.toolchain },
            });
        }

        const saved = await actions({ workspace: snapshot.workspace, subject: { resource: source.uri } });
        const location = saved.actions.find(action => action.id === "game.run")?.candidates[0]?.nativeEntryLocation;
        assert.equal(location?.contentDigest, sourceDigest(text));
        assert.equal(location?.revision, undefined);
        const helper = pathToFileURL(join(course, "src/main/sarga/example/Support.sarga")).href;
        await assertOnlyOwningBuild({ workspace: snapshot.workspace, subject: { resource: helper } });

        const changed = text.replace("class CoursePlan", "class ChangedPlan");
        assert.notEqual(changed, text);
        const next = { ...source, version: 2 };
        await sendDocumentChange("textDocument/didChange", next, {
            textDocument: { uri: next.uri, version: next.version }, contentChanges: [{ text: changed }],
        });
        await assert.rejects(actions(selection), /actions\.source-stale/u);
        await assertOnlyOwningBuild({ workspace: snapshot.workspace, subject: { source: next } });
        assert.equal(await readFile(file, "utf8"), text);
        await assert.rejects(access(join(course, ".gradle")), { code: "ENOENT" });
    } finally {
        await connection.sendNotification("textDocument/didClose", { textDocument: { uri: source.uri } });
    }
});

test("rechecks the versioned Kotlin Organize Imports preview and keeps it unavailable in Java", {
    skip: !installedSdk && "Set SARGA_SDK_EXECUTABLE to the installed SDK launcher.",
}, async () => {
    const kotlinProject = await authoringProject("Kotlin Source Review", "kotlin", "example/Review.sarga",
        "example.Review", reviewFixture);
    const javaProject = await authoringProject("Java Source Review", "java", "studio/GearPreview.sarga",
        "studio.GearPreview", javaFixture);
    try {
        const request = { ...kotlinProject.source, range: { start: 0, end: reviewFixture.length },
            action: "organizeImports", selection: {}, target: kotlinProject.target };
        const preview = await editPreview(request);
        assert.ok(preview.revision);
        const changes = preview.edit.documentChanges;
        assert.ok(changes?.length === 1 && "textDocument" in changes[0]);
        const removal = changes[0];
        assert.deepEqual(removal.textDocument, { uri: request.uri, version: 1 });
        assert.deepEqual(removal.edits.map(edit => [sourceSlice(reviewFixture, edit.range), edit.newText]),
            [["import java.io.File\n", ""]]);
        const approved = { reviewedPreviewRevision: preview.revision };
        assert.deepEqual(await editPreview({ ...request, selection: approved }), preview);
        const modified = await changeSource(kotlinProject.source, reviewFixture + "// later edit\n");
        await assert.rejects(editPreview({ ...request, version: modified.version, selection: approved }), /STALE_DOCUMENT/u);
        await assert.rejects(editPreview({ ...request, selection: approved }), /authoring\.edit-stale/u);

        const javaMenu = await actions({ workspace: javaProject.target.workspace, subject: { source: javaProject.source } });
        const organize = javaMenu.actions.find(action => action.id === "source.organize-imports");
        assert.ok(!organize || organize.diagnostic || organize.candidates.every(choice => choice.diagnostic));
        assert.equal(await readFile(kotlinProject.file, "utf8"), reviewFixture);
        assert.equal(await readFile(javaProject.file, "utf8"), javaFixture);
    } finally {
        await closeDocuments(kotlinProject.source, javaProject.source);
    }
});

test("keeps repeated Call Hierarchy ranges and versioned rename proposals scoped to unsaved callers", {
    skip: !installedSdk && "Set SARGA_SDK_EXECUTABLE to the installed SDK launcher.",
    timeout: 60000,
}, async () => {
    const review = await authoringProject("Kotlin Navigation Review", "kotlin", "example/Review.sarga",
        "example.Review", reviewFixture);
    const peerPath = join(review.root, "src/main/sarga/example/Peer.sarga");
    const peer = { ...review.source, uri: pathToFileURL(peerPath).href };
    const unsaved = peerFixture + "fun unsavedShade() = reviewShade()\n";
    await writeFile(peerPath, peerFixture);
    await openDocument(peer, "kotlin", peerFixture);
    const overlay = await changeSource(peer, unsaved);
    try {
        const declaration = { textDocument: { uri: review.source.uri }, position: { line: 5, character: 6 } };
        const items = await connection.sendRequest<CallHierarchyItem[]>("textDocument/prepareCallHierarchy", declaration);
        assert.equal(items.length, 1);
        const [item] = items;
        assert.equal(item.name, "reviewShade");
        const calls = await connection.sendRequest<CallHierarchyIncomingCall[]>("callHierarchy/incomingCalls", { item });
        const repeated = calls.find(call => call.from.name === "sameFileShades");
        const live = calls.find(call => call.from.name === "unsavedShade");
        assert.deepEqual(repeated?.fromRanges.map(range => sourceSlice(reviewFixture, range)), ["reviewShade()", "reviewShade()"]);
        assert.equal(live?.from.uri, peer.uri);
        assert.deepEqual(live?.fromRanges.map(range => sourceSlice(unsaved, range)), ["reviewShade()"]);

        const edit = await connection.sendRequest<WorkspaceEdit>("textDocument/rename", { ...declaration, newName: "toneShade" });
        const documents = edit.documentChanges;
        assert.ok(documents?.length === 2);
        const reviewed = documents.map(change => {
            assert.ok("textDocument" in change);
            assert.ok(change.edits.every(entry => entry.newText === "toneShade"));
            return change.textDocument;
        });
        assert.deepEqual(reviewed.sort((a, b) => a.uri.localeCompare(b.uri)), [
            { uri: peer.uri, version: overlay.version }, { uri: review.source.uri, version: review.source.version },
        ].sort((a, b) => a.uri.localeCompare(b.uri)));
        registerEditorHost();
        const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
        const { VsCodeSourceFeatures } = require("../src/VsCodeSourceFeatures") as typeof import("../src/VsCodeSourceFeatures");
        const bridge = require("./local/LanguageClientExports") as typeof import("./local/LanguageClientExports");
        editor.resetEditor(URI.file(review.root));
        bridge.useLanguageConnection(connection);
        const feature = new VsCodeSourceFeatures({ asAbsolutePath: (path: string) => join(process.cwd(), path) } as vscode.ExtensionContext,
            editor.window.createOutputChannel() as unknown as vscode.LogOutputChannel);
        const token = new CancellationTokenSource();
        try {
            await feature.start();
            const main = await editor.workspace.openTextDocument(URI.parse(review.source.uri));
            const related = await editor.workspace.openTextDocument(URI.parse(peer.uri));
            const end = related.positionAt(peerFixture.length);
            related.apply([new editor.TextEdit(new editor.Range(end, end), unsaved.slice(peerFixture.length))]);
            const client = feature.client as unknown as InstanceType<typeof bridge.LanguageClient>;
            const position = new editor.Position(declaration.position.line, declaration.position.character) as unknown as vscode.Position;
            const rename = (signal = CancellationToken.None) => Promise.resolve(client.reviewRename(
                main as unknown as vscode.TextDocument, position, "toneShade", signal));
            const local = "node-editor";
            const modal = "Review Rename Sarga Symbol";
            const cancelled = rename();
            await assertDialog(local, modal, "Peer.sarga", 12000);
            await chooseDialogButton(local, modal, "Cancel");
            assert.equal(await cancelled, undefined);
            const interrupted = rename(token.token);
            await assertDialog(local, modal, "Before: reviewShade", 12000);
            token.cancel();
            await chooseDialogButton(local, modal, "Apply");
            assert.equal(await interrupted, undefined);
            const pending = rename();
            await assertDialog(local, modal, "After: toneShade", 12000);
            await chooseDialogButton(local, modal, "Apply");
            const approved = await pending;
            assert.ok(approved);
            assert.ok(await editor.workspace.applyEdit(approved as unknown as InstanceType<typeof editor.WorkspaceEdit>));
            assert.match(main.getText(), /fun toneShade/u);
            assert.match(related.getText(), /unsavedShade\(\) = toneShade\(\)/u);
        } finally {
            token.dispose();
            await feature.stop();
            bridge.useLanguageConnection(undefined);
            editor.resetEditor(URI.file(review.root));
        }
        assert.equal(await readFile(review.file, "utf8"), reviewFixture);
        assert.equal(await readFile(peerPath, "utf8"), peerFixture);
    } finally {
        await closeDocuments(review.source, peer);
    }
});

test("previews Kotlin refactors against the exact source, symbol and open destination", {
    skip: !installedSdk && "Set SARGA_SDK_EXECUTABLE to the installed SDK launcher.",
}, async () => {
    const refactor = await authoringProject("Kotlin Refactor Review", "kotlin", "example/Refactor.sarga",
        "example.Refactor", refactorFixture);
    const destination = await openKotlinFixture(refactor.root, "Destination.sarga", moveDestinationFixture);
    const members = await openKotlinFixture(refactor.root, "Members.sarga", memberFixture);
    const edit = (source: ActionSource, action: string, selection: SourceEditSelection) =>
        editPreview({ ...source, action, selection, target: refactor.target });
    const context = (source: ActionSource) => requestWorkflow<SourceEditContext>(
        connection, "sarga/authoring/editContext", { ...source, target: refactor.target }, ignoreDiagnostics);
    try {
        const expression = selectSource(refactor.source, refactorFixture, "3 + 4");
        const extract = await edit(expression, "extract", { declarationKind: "variable", name: "totalHeat" });
        const extracted = proposedSource(extract.edit, expression, refactorFixture);
        assert.match(extracted, /val totalHeat: Int = 3 \+ 4/u);
        assert.match(extracted, /return totalHeat/u);

        const declaration = selectSource(refactor.source, refactorFixture, "movableShade");
        const movable = (await context(declaration)).symbol?.symbolId;
        assert.ok(movable);
        const end = moveDestinationFixture.length;
        const move = await edit(declaration, "move", { symbolId: movable, destination: {
            uri: destination.uri, revision: destination.version, range: { start: end, end },
        } });
        assert.doesNotMatch(proposedSource(move.edit, declaration, refactorFixture), /fun movableShade/u);
        assert.match(proposedSource(move.edit, destination, moveDestinationFixture), /private fun movableShade\(\) = 9/u);

        const use = selectSource(refactor.source, refactorFixture, "return radius");
        const variable = { ...use, range: { start: use.range.start + "return ".length, end: use.range.end } };
        const inlinedSymbol = (await context(variable)).symbol?.symbolId;
        assert.ok(inlinedSymbol);
        const inline = await edit(variable, "inline", { symbolId: inlinedSymbol, usage: "allInScope" });
        const inlined = proposedSource(inline.edit, variable, refactorFixture);
        assert.match(inlined, /return \("studio" as kotlin\.String\)/u);
        assert.doesNotMatch(inlined, /val radius/u);

        const type = selectSource(members, memberFixture, "DefaultLighting");
        const shade = (await context(type)).candidates.find(candidate => candidate.kind === "generateMembers" && candidate.label === "shade");
        assert.ok(shade);
        const generated = await edit(type, "generateMembers", { typeSymbolId: shade.symbolId, memberIds: [shade.id] });
        assert.match(proposedSource(generated.edit, type, memberFixture), /override fun shade\(\): Int/u);
        assert.equal(await readFile(refactor.file, "utf8"), refactorFixture);
        assert.equal(await readFile(new URL(destination.uri), "utf8"), moveDestinationFixture);
        assert.equal(await readFile(new URL(members.uri), "utf8"), memberFixture);
    } finally {
        await closeDocuments(refactor.source, destination, members);
    }
});

test("applies reviewed imports and refactors through the adapter using the installed SDK", {
    skip: !installedSdk && "Set SARGA_SDK_EXECUTABLE to the installed SDK launcher.",
    timeout: 60000,
}, async () => {
    registerEditorHost();
    const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
    const { VsCodeSourceActions } = require("../src/VsCodeSourceActions") as typeof import("../src/VsCodeSourceActions");
    const scene = await authoringProject("Source Action Reviews", "kotlin", "example/Refactor.sarga", "example.Refactor", refactorFixture);
    const destination = await openKotlinFixture(scene.root, "Destination.sarga", moveDestinationFixture);
    const members = await openKotlinFixture(scene.root, "Members.sarga", memberFixture);
    const imports = await authoringProject("Adapter Import Review", "kotlin", "example/Review.sarga", "example.Review", reviewFixture);
    editor.resetEditor(URI.file(scene.root));
    const project = await open(scene.root);
    const actions = new Map(new VsCodeSourceActions({
        read: (method, input, token) => requestWorkflow(connection, method, input, ignoreDiagnostics, token),
    }, {
        projectFor: async () => ({ root: project.workspace.root, project, needsImport: false, diagnostics: [] }),
    }).handlers());
    const local = "node-editor";
    const sdkReviewTimeout = 12_000;
    const openEditor = async (source: ActionSource) => {
        const document = await editor.workspace.openTextDocument(URI.parse(source.uri));
        await editor.window.showTextDocument(document);
        return document;
    };
    const invoke = async (id: string, label: string, source: ActionSource, selection: string, atLast = false) => {
        const document = await openEditor(source);
        const offset = atLast ? document.getText().lastIndexOf(selection) : document.getText().indexOf(selection);
        assert.ok(offset >= 0);
        editor.selectRange(new editor.Range(document.positionAt(offset), document.positionAt(offset + selection.length)));
        const selected = { ...source, version: document.version, range: { start: offset, end: offset + selection.length } };
        const target = source.uri === imports.source.uri ? imports.target : scene.target;
        const handler = actions.get(id);
        assert.ok(handler);
        await handler({
            selection: { workspace: target.workspace, subject: { source: selected } },
            scope: { workspace: target.workspace, preferredTarget: target },
            action: { id, label, candidates: [] },
            candidate: { label, target, requiresGradlePreparation: false },
        });
    };
    const review = (operation: Promise<void>, title: string, detail: string) => Promise.race([
        assertDialog(local, title, detail, sdkReviewTimeout),
        operation.then(() => { throw new Error(`The SDK returned no review for ${title}.`); }),
    ]);
    try {
        const importDoc = await openEditor(imports.source);
        const cancelled = invoke("source.organize-imports", "Organize Imports", imports.source, "");
        await review(cancelled, "Review Organize Imports", "import java.io.File");
        await chooseDialogButton(local, "Review Organize Imports", "Cancel");
        await cancelled;
        assert.equal(importDoc.getText(), reviewFixture);
        const remove = invoke("source.organize-imports", "Organize Imports", imports.source, "");
        await review(remove, "Review Organize Imports", "import java.io.File");
        await chooseDialogButton(local, "Review Organize Imports", "Apply", sdkReviewTimeout);
        await remove;
        assert.doesNotMatch(importDoc.getText(), /import java\.io\.File/u);
        assert.match(importDoc.getText(), /import java\.net\.URI as Url/u);

        const sourceDoc = await openEditor(scene.source);
        const create = invoke("source.extract", "Extract", scene.source, "3 + 4");
        await chooseQuickPickItem(local, "Extract Sarga Declaration", "Variable");
        await fillInputBox(local, "Name the extracted variable", "totalHeat");
        await editor.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseDialogButton(local, "Review Extract", "Apply", sdkReviewTimeout);
        await create;
        assert.match(sourceDoc.getText(), /return totalHeat/u);
        let current = await changeSource(scene.source, sourceDoc.getText());

        const destDoc = await openEditor(destination);
        const move = invoke("source.move", "Move", current, "movableShade");
        await chooseQuickPickItem(local, "Move Sarga Declaration", destDoc.fileName);
        await review(move, "Review Move", destDoc.fileName);
        await chooseDialogButton(local, "Review Move", "Apply");
        await move;
        assert.doesNotMatch(sourceDoc.getText(), /fun movableShade/u);
        assert.match(destDoc.getText(), /private fun movableShade\(\) = 9/u);
        current = await changeSource(current, sourceDoc.getText());

        const inline = invoke("source.inline", "Inline", current, "radius", true);
        await chooseQuickPickItem(local, "Inline Sarga Symbol", "All uses in scope");
        await chooseDialogButton(local, "Review Inline", "Apply", sdkReviewTimeout);
        await inline;
        assert.match(sourceDoc.getText(), /return \("studio" as kotlin\.String\)/u);

        const memberDoc = await openEditor(members);
        const generate = invoke("source.generate-members", "Generate Members", members, "DefaultLighting");
        await chooseQuickPickItem(local, "Generate Sarga Members", "shade", true);
        await editor.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
        await chooseDialogButton(local, "Review Generate Members", "Apply", sdkReviewTimeout);
        await generate;
        assert.match(memberDoc.getText(), /override fun shade\(\): Int/u);
        assert.equal(await readFile(scene.file, "utf8"), refactorFixture);
        assert.equal(await readFile(new URL(destination.uri), "utf8"), moveDestinationFixture);
        assert.equal(await readFile(new URL(members.uri), "utf8"), memberFixture);
        assert.equal(await readFile(imports.file, "utf8"), reviewFixture);
    } finally {
        editor.resetEditor(URI.file(scene.root));
        await closeDocuments(scene.source, destination, members, imports.source);
    }
});

test("publishes saved inventory changes on the exact owning workspace", async () => {
    const [studio, game] = await Promise.all([project("Lotus Ring Live", "kotlin"), project("Beacon Course Live", "java")]);
    const [animation, course] = await Promise.all([open(studio), open(game)]);
    const board = join(studio, "ring", "src/main/storyboards/lotus-ring/1.0.0/storyboard.yaml");
    const pipeline = join(game, "delivery/package/pipeline/beacon-package.yaml");
    await Promise.all([mkdir(dirname(board), { recursive: true }), mkdir(dirname(pipeline), { recursive: true })]);
    await Promise.all([
        writeFile(board, "title: Lotus Ring Production\n"),
        writeFile(pipeline, "name: Beacon Package\n"),
    ]);
    const updates: WorkspaceInventoryChange[] = [];
    const listener = connection.onNotification("sarga/inventoryChanged", (change: WorkspaceInventoryChange) => updates.push(change));
    try {
        await connection.sendNotification("workspace/didChangeWatchedFiles", { changes: [
            { uri: URI.file(board).toString(), type: 1 },
            { uri: URI.file(board).toString(), type: 2 },
            { uri: URI.file(pipeline).toString(), type: 1 },
        ] });
        await until(() => updates.length === 2 ? true : undefined, "one inventory event per workspace");
        assert.deepEqual(updates.find(change => change.workspace.root === animation.workspace.root),
            { workspace: animation.workspace, sections: ["STORYBOARDS"], sequence: 1 });
        assert.deepEqual(updates.find(change => change.workspace.root === course.workspace.root),
            { workspace: course.workspace, sections: ["PIPELINES"], sequence: 1 });
        await connection.sendNotification("workspace/didChangeWatchedFiles", {
            changes: [{ uri: URI.file(pipeline).toString(), type: 3 }],
        });
        await until(() => updates.length === 3 ? true : undefined, "next inventory sequence");
        assert.deepEqual(updates.at(-1), { workspace: course.workspace, sections: ["PIPELINES"], sequence: 2 });
    } finally { listener.dispose(); }
});

test("binds the production extension to the live language server and clears detached workspaces", async () => {
    registerEditorHost();
    const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
    const { useLanguageConnection } = require("./local/LanguageClientExports") as typeof import("./local/LanguageClientExports");
    const plugin = require("../src/extension") as typeof import("../src/extension");
    type EditorContext = Parameters<typeof plugin.activate>[0];
    const [studio, tools] = await Promise.all([project("Adapter Studio", "kotlin"), project("Adapter Tools", "java")]);
    const studioUri = URI.file(studio);
    const toolsUri = URI.file(tools);
    const boards = join(sandbox, "Editorial Boards");
    const lockDirectory = join(boards, "gradle");
    const boardsUri = URI.file(boards);
    const storyboards = join(boards, "src/main/storyboards");
    await mkdir(storyboards, { recursive: true });
    await writeFile(join(storyboards, "library.yaml"), "library: { id: editorial }\n");
    await mkdir(lockDirectory, { recursive: true });
    await writeFile(join(lockDirectory, "presentation.lock.json"), JSON.stringify({
        schemaVersion: 1, pluginId: "aurora.dreamiverse.sarga.presentation", version: "98.3.0", manifestSha256: "f".repeat(64),
    }));
    const kotlinFile = URI.file(join(studio, "Studio.sarga"));
    const javaFile = URI.file(join(tools, "Tools.sarga"));
    await Promise.all([writeFile(kotlinFile.fsPath, "val light = 3\n"), writeFile(javaFile.fsPath, "class Tools {}\n")]);
    editor.resetEditor(studioUri);
    editor.setFolders([studioUri, toolsUri, boardsUri]);
    const kotlinDoc = await editor.workspace.openTextDocument(kotlinFile);
    assert.equal(kotlinDoc.languageId, "sarga");
    const context = {
        extensionUri: URI.file(process.cwd()),
        workspaceState: { get: (_name: string, value: unknown) => value, update: async () => {} },
        asAbsolutePath: (path: string) => join(process.cwd(), path),
    } as unknown as EditorContext;
    useLanguageConnection(connection);
    let sidebar: ReturnType<typeof editor.openSidebar>;
    try {
        await plugin.activate(context);
        sidebar = editor.openSidebar("sarga.projects");
        assert.ok(sidebar);
        sidebar.evaluate("true");
        for (const removed of ["sarga.importProject", "sarga.refreshInventory", "sarga.chooseProject"]) {
            assert.equal(editor.registeredCommand(removed), false);
        }
        assert.equal(editor.registeredCommand("sarga.pipelineSourceActions"), false);
        assert.equal(editor.registeredCommand("sarga.debugGame"), false);
        await open(studio);
        await open(tools);
        await until(() => kotlinDoc.languageId === "sarga-kotlin" ? true : undefined, "Kotlin project recognition");
        const javaDoc = await editor.workspace.openTextDocument(javaFile);
        await until(() => javaDoc.languageId === "sarga-java" ? true : undefined, "Java project recognition");
        const galleryWorkspace = await requestWorkflow<PresentationWorkspaceSnapshot>(
            connection, "sarga/project/openPresentation", { root: boardsUri.toString() }, ignoreDiagnostics,
        );
        assert.equal(galleryWorkspace.workspace.root, uri(boards));
        await until(() => sidebar?.evaluate(`Array.from(document.querySelectorAll("#projects option"),
            option => option.textContent).includes("Editorial Boards")`) ? true : undefined, "project dropdown includes Presentation");
        sidebar.evaluate(`(() => {
            const select = document.querySelector("#projects");
            select.value = Array.from(select.options).find(option => option.textContent === "Editorial Boards").value;
            select.dispatchEvent(new Event("change"));
        })()`);
        await until(() => sidebar?.evaluate(`Array.from(document.querySelectorAll(".summary"))
            .some(row => row.textContent === "View Storyboards")`) ? true : undefined, "storyboard action in selected project");
        sidebar.evaluate(`Array.from(document.querySelectorAll(".summary"))
            .find(row => row.textContent === "View Storyboards").click()`);
        await assertWorkbenchNotification("node-editor", "PRESENTATION_PIN_NOT_INSTALLED");
        editor.setFolders([toolsUri]);
        await until(() => kotlinDoc.languageId === "sarga" ? true : undefined, "dialect cleared for detached workspace");
        assert.equal(javaDoc.languageId, "sarga-java");
        await until(() => sidebar?.evaluate(`document.querySelector("#projects").options.length === 1 &&
            document.querySelector("#projects").selectedOptions[0].textContent === "Adapter Tools"`) ? true : undefined,
        "remaining workspace selected");
        assert.equal(await readFile(kotlinFile.fsPath, "utf8"), "val light = 3\n");
    } finally {
        sidebar?.dispose();
        await plugin.deactivate();
        useLanguageConnection(undefined);
        editor.resetEditor(studioUri);
    }
    assert.equal(editor.openSidebar("sarga.projects"), undefined);
    assert.equal(editor.registeredCommand("sarga.debugGame"), false);
    await assert.rejects(plugin.activate(context), /needs a live language-server connection/u);
    assert.equal(editor.openSidebar("sarga.projects"), undefined);
    await plugin.deactivate();
});

const lotusRingRoot = process.env.SARGA_TEST_LOTUS_RING_ROOT;
const qualificationRoot = lotusRingRoot ?? process.env.SARGA_VINYASA_WORKSPACE_ROOT;
test("opens the Sarga sidebar and switches between the real workspace projects", { skip: !qualificationRoot }, async () => {
    registerEditorHost();
    const editor = require("./local/EditorApi") as typeof import("./local/EditorApi");
    const { useLanguageConnection } = require("./local/LanguageClientExports") as typeof import("./local/LanguageClientExports");
    const { assertWebview, webviewTabs } = require("./local/EditorWebviews") as typeof import("./local/EditorWebviews");
    const extension = process.env.SARGA_TEST_INSTALLED_VSIX ?? process.cwd();
    const plugin = (process.env.SARGA_TEST_INSTALLED_VSIX
        ? require(join(extension, "out/src/extension")) : require("../src/extension")) as typeof import("../src/extension");
    const workspace = await realpath(qualificationRoot!);
    const code = URI.file(workspace);
    const expected = lotusRingRoot ? ["kotlin", "java"] :
        ["sarga-lotus-ring/kotlin", "sarga-lotus-ring/java", "sarga-beacon-run-game/kotlin", "sarga-beacon-run-game/java", "sarga-tenali-and-the-thieves"];
    const context = {
        extensionUri: URI.file(extension),
        workspaceState: { get: (_name: string, value: unknown) => value, update: async () => {} },
        asAbsolutePath: (path: string) => join(extension, path),
    } as unknown as Parameters<typeof plugin.activate>[0];
    editor.resetEditor(code);
    editor.setFolders([code]);
    useLanguageConnection(connection);
    let sidebar: ReturnType<typeof editor.openSidebar>;
    const canProvision = process.platform === "darwin" && process.arch === "arm64" &&
        await access(join(extension, "presentation", "trust.json")).then(() => true, () => false);
    const findFiles = editor.workspace.findFiles;
    let searching = false;
    let finishSearch!: () => void;
    const searchGate = new Promise<void>(resolve => { finishSearch = resolve; });
    if (canProvision) {
        editor.workspace.findFiles = async (_pattern, _exclude, maxResults) => {
            assert.equal(maxResults, 1, "Warm-up should resolve only the first catalogue.");
            searching = true;
            await searchGate;
            return [];
        };
    }
    const activation = plugin.activate(context);
    try {
        if (canProvision) {
            await until(() => searching || undefined, "background Presentation catalogue discovery");
            await assertResolvesBefore(activation, 3_000, "Sarga activation while Presentation discovery is pending");
        } else {
            await activation;
        }
        sidebar = editor.openSidebar("sarga.projects");
        assert.ok(sidebar);
        sidebar.evaluate("true");
        if (process.env.SARGA_TEST_IDE_PATH) {
            const expectedSdk = await realpath(join(process.env.HOME!, ".local", "bin", "sarga"));
            const beacon = await requestWorkflow<ProjectSnapshot>(connection, "sarga/project/open",
                { root: uri(join(workspace, "sarga-beacon-run-game/java")) }, ignoreDiagnostics);
            assert.ok(beacon.targets.length > 0, "The active SDK must return Beacon Run's target facts.");
            assert.ok(beacon.targets.every(target => target.ref.sdk === expectedSdk));
        }
        await connection.sendNotification("workspace/didChangeWorkspaceFolders", {
            event: { added: [{ uri: uri(workspace), name: "code" }], removed: [] },
        });
        for (const relativeRoot of expected) {
            const root = uri(join(workspace, relativeRoot));
            const expression = `[...document.querySelector("#projects").options].find(option =>
                option.value.replace(/\\/$/u, "") === ${JSON.stringify(root.replace(/\/$/u, ""))})`;
            await until(() => sidebar?.evaluate(`!!(${expression})`) ? true : undefined,
                `discovery of ${relativeRoot}`, 30_000);
            sidebar.evaluate(`(() => {
                const picker = document.querySelector("#projects");
                picker.value = (${expression}).value;
                picker.dispatchEvent(new Event("change"));
            })()`);
            await until(() => sidebar?.evaluate(`document.querySelector("#projects").value.replace(/\\/$/u, "") ===
                ${JSON.stringify(root.replace(/\/$/u, ""))}`) ? true : undefined, `selection of ${relativeRoot}`, 10_000);
            await editor.commands.executeCommand("sarga.settings");
            await assertWebview("", "Sarga Settings",
                'document.querySelector("h2")?.textContent !== "Project" && ' +
                '[...document.querySelectorAll("nav button")].some(button => button.textContent === "Tools")');
        }
        const options = sidebar.evaluate(`[...document.querySelector("#projects").options].map(option =>
            [option.value.replace(/\\/$/u, ""), option.textContent])`) as [string, string][];
        assert.deepEqual(Array.from(options, ([root]) => root).sort(), expected.map(root => uri(join(workspace, root)).replace(/\/$/u, "")).sort());
        if (!lotusRingRoot) {
            assert.deepEqual(Array.from(options, ([, label]) => label), [
                "Beacon Run Game · Java", "Beacon Run Game · Kotlin", "Lotus Ring · Java", "Lotus Ring · Kotlin", "Tenali And The Thieves",
            ]);
            const rows = (label: string, branch = 'document.querySelector("#items")') =>
                `[...(${branch})?.querySelectorAll(":scope > li > .tree-row > .summary") ?? []]
                    .find(row => row.textContent === ${JSON.stringify(label)})`;
            const find = async (label: string, branch?: string) => {
                const locator = rows(label, branch);
                try {
                    await until(() => sidebar?.evaluate(`!!(${locator})`) ? true : undefined, label, 20_000);
                } catch (failure) {
                    const visible = sidebar?.evaluate('[...document.querySelectorAll(".summary")].map(row => row.textContent).slice(-24).join(", ")');
                    throw new Error(`${String(failure)}. Sidebar rows: ${visible}`, { cause: failure });
                }
                return locator;
            };
            const toggle = async (label: string, branch?: string) => {
                const locator = await find(label, branch);
                sidebar?.evaluate(`(${locator}).parentElement.querySelector(".disclosure").click()`);
                return `(${locator})?.parentElement.nextElementSibling`;
            };
            const modules = await toggle("Modules");
            await find("places", modules);
            assert.equal(sidebar.evaluate(`!![...document.querySelectorAll(".summary")].find(row =>
                row.textContent === "Root module" || row.textContent.startsWith(":") || row.textContent === "components")`), false);
            await find("hampi", await toggle("places", modules));
            let branch = await toggle("Storyboards");
            for (const owner of ["Places", "Hampi", "City Life", "Story", "Film Development", "Beat Design"]) {
                branch = await toggle(owner, branch);
            }
            const cityScale = `[...document.querySelectorAll(".summary")].find(row => row.textContent.includes("City Scale"))`;
            await until(() => sidebar?.evaluate(`!!(${cityScale})`) ? true : undefined, "Tenali City Scale", 30_000);
            sidebar.evaluate(`(${cityScale}).click()`);
            const player = () => webviewTabs().find(panel => panel.label === "Storyboard Player");
            try {
                await until(() => player()?.evaluate('!!document.querySelector("iframe, img") && !document.querySelector("[role=alert]")')
                    ? true : undefined, "rendered City Scale panel", 15_000);
            } catch (failure) {
                throw new Error(`${String(failure)}. Player: ${player()?.evaluate("document.querySelector('[role=alert]')?.textContent ?? document.querySelector('[role=status]')?.textContent")}`,
                    { cause: failure });
            }
            assert.equal((sidebar.evaluate('document.querySelector("#projects").options.length') as number), 5);
            sidebar.evaluate(`(() => {
                const select = document.querySelector("#projects");
                select.value = [...select.options].find(option => option.textContent === "Beacon Run Game · Java").value;
                select.dispatchEvent(new Event("change"));
            })()`);
            const pipelines = await toggle("Pipelines");
            const openSource = async (label: string, branch: string, expected: string, declaration: string) => {
                const locator = await find(label, branch);
                const context = sidebar?.evaluate(`JSON.parse((${locator}).parentElement.dataset.vscodeContext)`);
                assert.ok((context as Record<string, unknown>)["sargaItem.source"], `Open Source for ${label}`);
                await editor.commands.executeCommand("sarga.projectItem.source", context);
                const file = join(workspace, "sarga-beacon-run-game/java", expected);
                assert.equal(editor.explorerSelections.at(-1)?.fsPath, file, `Explorer selection for ${label}`);
                const displayed = editor.window.activeTextEditor;
                assert.equal(displayed?.document.uri.fsPath, file);
                assert.match(displayed!.document.getText(displayed!.selection), new RegExp(declaration, "u"));
            };
            await openSource("beacon-package", pipelines, "delivery/package/pipeline/beacon-package.yaml", "pipeline");
            const packageStages = await toggle("beacon-package", pipelines);
            await openSource("beacon-course", packageStages,
                "assemblies/beacon-course/src/main/sarga/beaconrun/BeaconContent.sarga", "BeaconContent");
            assert.equal(sidebar.evaluate(`[...document.querySelectorAll(".summary")].some(row =>
                /does not advertise|does not expose a CLI operation/u.test(row.textContent))`), false);
            assert.equal(sidebar.evaluate(`[...document.querySelectorAll(".summary")].some(row => row.textContent === "City Life")`), false);
        }
    } finally {
        finishSearch();
        editor.workspace.findFiles = findFiles;
        sidebar?.dispose();
        await plugin.deactivate();
        useLanguageConnection(undefined);
        editor.resetEditor(URI.file(sandbox));
    }
});

async function assertResolvesBefore(promise: Promise<unknown>, timeout: number, label: string): Promise<void> {
    let timer: ReturnType<typeof setTimeout> | undefined;
    try {
        await Promise.race([promise, new Promise<never>((_resolve, reject) => {
            timer = setTimeout(() => reject(new Error(`Timed out waiting for ${label}.`)), timeout);
        })]);
    } finally {
        clearTimeout(timer);
    }
}

async function openKotlinFixture(root: string, name: string, text: string): Promise<ActionSource> {
    const file = join(root, "src/main/sarga/example", name);
    await writeFile(file, text);
    const source: ActionSource = { uri: pathToFileURL(file).href, version: 1, range: { start: 0, end: 0 } };
    await openDocument(source, "kotlin", text);
    return source;
}

function selectSource(source: ActionSource, text: string, term: string): ActionSource {
    const start = text.indexOf(term);
    assert.notEqual(start, -1, term);
    return { ...source, range: { start, end: start + term.length } };
}

function proposedSource(preview: WorkspaceEdit, source: ActionSource, original: string): string {
    const document = preview.documentChanges?.find(change => "textDocument" in change && change.textDocument.uri === source.uri);
    assert.ok(document && "textDocument" in document);
    assert.equal(document.textDocument.version, source.version);
    const edits = document.edits.map(edit => ({
        start: sourceOffset(original, edit.range.start), end: sourceOffset(original, edit.range.end), text: edit.newText,
    })).sort((a, b) => b.start - a.start);
    return edits.reduce((text, edit) => text.slice(0, edit.start) + edit.text + text.slice(edit.end), original);
}

async function authoringProject(name: string, dialect: "kotlin" | "java", relativeSource: string, providerClass: string, text: string) {
    const root = await project(name, dialect);
    const sourceRoot = "src/main/sarga";
    const file = join(root, sourceRoot, relativeSource);
    await mkdir(dirname(file), { recursive: true });
    await Promise.all([
        writeFile(file, text),
        writeFile(join(root, "sarga.project.json"), JSON.stringify({
            schemaVersion: 1, dialect, projects: [{ projectPath: ":", directory: "" }],
            targets: [{ id: ":main", kind: "MODEL", providerClass,
                sourceRoots: [{ id: "main", sargaRoot: sourceRoot, kotlinRoot: "src/main/kotlin" }] }],
        })),
    ]);
    const snapshot = await open(root);
    const target = snapshot.targets.find(item => item.ref.target === "main")?.ref;
    assert.ok(target, `The installed SDK must discover the published ${dialect} target.`);
    const source: ActionSource = { uri: pathToFileURL(file).href, version: 1, range: { start: 0, end: 0 } };
    await openDocument(source, dialect, text);
    return { root, file, target, source };
}

function openDocument(source: ActionSource, dialect: "kotlin" | "java", text: string): Promise<void> {
    return sendDocumentChange("textDocument/didOpen", source, {
        textDocument: { uri: source.uri, languageId: `sarga-${dialect}`, version: source.version, text },
    });
}

async function changeSource(source: ActionSource, text: string): Promise<ActionSource> {
    const versioned = { ...source, version: source.version + 1 };
    await sendDocumentChange("textDocument/didChange", versioned, {
        textDocument: { uri: source.uri, version: versioned.version }, contentChanges: [{ text }],
    });
    return versioned;
}

async function closeDocuments(...sources: ActionSource[]): Promise<void> {
    await Promise.all(sources.map(source =>
        connection.sendNotification("textDocument/didClose", { textDocument: { uri: source.uri } })));
}

test("reports the actual Gradle preparation failure and retries the same published target", {
    skip: !installedSdk && "Set SARGA_SDK_EXECUTABLE to the installed SDK launcher.",
    timeout: 120_000,
}, async () => {
    assert.ok(installedSdk);
    const root = join(sandbox, "Gradle Review Studio");
    const unrelated = await open(java);
    await execute(installedSdk, ["init", root], { timeout: 25_000 });
    await writeFile(join(root, "sarga.project.json"), JSON.stringify({
        schemaVersion: 1, projects: [{ projectPath: ":", directory: "" }],
        targets: [{ id: ":main", kind: "MODEL", providerClass: "example.MainModel",
            sourceRoots: [{ id: "main", sargaRoot: "src/main/sarga", kotlinRoot: "src/main/kotlin" }] }],
    }));
    const opened = await open(root);
    const model = opened.targets.find(item => item.ref.target === "main");
    assert.ok(model);
    const selection: ActionContextSelection = { workspace: opened.workspace, subject: { target: model.ref } };
    const context = await actions(selection);
    const action = context.actions.find(item => item.id === "project.resolve-dependencies");
    const candidate = action?.candidates.find(item => item.target?.target === "main");
    assert.ok(action && candidate?.requiresGradlePreparation && candidate.preparationFingerprint);
    const grant: ActionGrant = { workspace: opened.workspace, action: "gradle.import",
        selectionFingerprint: candidate.preparationFingerprint, trusted: true, confirmation: randomUUID() };
    const prepare = (approval: ActionGrant) => operation<PreparedActionContext>("sarga/project/prepareAction", {
        grant: approval, selection: { context: selection, actionId: action.id, candidate, source: context.scope.source },
    });
    await assert.rejects(prepare({ ...grant, trusted: false }), /project\.unapproved/u);
    await assert.rejects(access(join(root, ".gradle")), { code: "ENOENT" });
    const build = join(root, "build.gradle.kts");
    const original = await readFile(build, "utf8");
    const failure = "The reviewed lighting dependency cannot be configured.";
    try {
        await writeFile(build, `${original}\nerror(${JSON.stringify(failure)})\n`);
        await assert.rejects(prepare(grant), /gradle\.failed:[\s\S]*The reviewed lighting dependency cannot be configured\./u);
        const current = await requestWorkflow<ProjectSnapshot>(connection, "sarga/project/current", opened.workspace, ignoreDiagnostics);
        assert.deepEqual(current.workspace, opened.workspace);
        assert.ok(current.problems.some(item => item.code === "project.refresh-failed" && item.message.includes(failure)));
    } finally {
        await writeFile(build, original);
    }
    const prepared = await prepare(grant);
    assert.equal(prepared.target?.ref.target, "main");
    assert.equal(prepared.target?.ref.workspace.revision, opened.workspace.revision + 1);
    assert.deepEqual(prepared.context?.scope.preferredTarget, prepared.target?.ref);
    assert.equal(prepared.reviewRequired, false);
    assert.deepEqual(prepared.diagnostics, []);
    assert.deepEqual((await open(java)).workspace, unrelated.workspace);
    await assert.rejects(access(join(root, "build/sarga/targets/main/compiled/code.jar")), { code: "ENOENT" });
});

function operation<T>(method: string, input: unknown): Promise<T> {
    return requestWorkflow(connection, method, { input, progressToken: randomUUID() }, ignoreDiagnostics);
}

function editPreview(request: ActionSource & {
    action: string; selection: SourceEditSelection; target: TargetRef;
}): Promise<{ edit: WorkspaceEdit; revision?: string; diagnostics: readonly Diagnostic[] }> {
    return requestWorkflow(connection, "sarga/authoring/editPreview", request, ignoreDiagnostics);
}

function sourceSlice(text: string, range: Range): string {
    return text.slice(sourceOffset(text, range.start), sourceOffset(text, range.end));
}

function sourceOffset(text: string, position: Position): number {
    return text.split("\n").slice(0, position.line).reduce((total, line) => total + line.length + 1, position.character);
}

function actions(selection: ActionContextSelection): Promise<ActionContextResult> {
    return requestWorkflow(connection, "sarga/actions/context", selection, ignoreDiagnostics);
}

async function assertOnlyOwningBuild(selection: ActionContextSelection): Promise<void> {
    const context = await actions(selection);
    assert.ok(context.actions.some(action => action.id === "build.owning-target"));
    assert.deepEqual(runEntries(context, selection, "run"), []);
    assert.deepEqual(runEntries(context, selection, "debug"), []);
}

async function sendDocumentChange(notification: string, source: ActionSource, update: object): Promise<void> {
    let unregister = () => {};
    const published = new Promise<void>(resolve => {
        const subscription = connection.onNotification("textDocument/publishDiagnostics", (message: { uri: string; version?: number }) => {
            if (message.uri === source.uri && message.version === source.version) resolve();
        });
        unregister = () => subscription.dispose();
    });
    try {
        await connection.sendNotification(notification, update);
        await published;
    } finally {
        unregister();
    }
}

async function project(name: string, dialect: "kotlin" | "java"): Promise<string> {
    const folder = join(sandbox, name);
    await mkdir(folder);
    await Promise.all([
        writeFile(join(folder, "settings.gradle.kts"), `rootProject.name = ${JSON.stringify(name)}\n`),
        writeFile(join(folder, "gradle.properties"), `sarga.dialect=${dialect}\n`),
    ]);
    return folder;
}

function open(folder: string): Promise<ProjectSnapshot> {
    return requestWorkflow(connection, "sarga/project/open", { root: uri(folder) }, ignoreDiagnostics);
}

function uri(folder: string): string {
    return pathToFileURL(folder + sep).href;
}
