import { strict as assert } from "node:assert";
import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { once } from "node:events";
import { access, cp, mkdir, mkdtemp, readFile, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, sep } from "node:path";
import { after, before, test } from "node:test";
import { pathToFileURL } from "node:url";
import { CancellationTokenSource, createMessageConnection, type MessageConnection } from "vscode-jsonrpc/node";
import type { ActionContextResult, ActionContextSelection, ActionSource } from "../src/ActionContextProtocol";
import { pinRunSource, runEntries, sourceDigest } from "../src/RunEntrySelections";
import type { BuildAction, Diagnostic, ProjectSnapshot } from "../src/SargaProtocol";
import { requestWorkflow } from "../src/WorkflowRequests";

let sandbox: string;
let kotlin: string;
let java: string;
let server: ChildProcessWithoutNullStreams;
let connection: MessageConnection;
const ignoreDiagnostics = () => undefined;
const courseFixture = process.env.SARGA_LSP_V9_COURSE_PROJECT;

before(async () => {
    const libraries = process.env.SARGA_TEST_LSP_LIB;
    assert.ok(libraries, "Run the Gradle integrationTest task to prepare the local language server.");
    sandbox = await realpath(await mkdtemp(join(tmpdir(), "sarga-vscode-protocol-")));
    [kotlin, java] = await Promise.all([project("Kotlin Studio", "kotlin"), project("Java Tools", "java")]);
    const executable = process.platform === "win32" ? "java.exe" : "java";
    const launcher = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, "bin", executable) : executable;
    server = spawn(launcher, ["-Djava.awt.headless=true", "-cp", join(libraries, "*"),
        "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain", "--stdio"]);
    server.stderr.on("data", chunk => process.stderr.write(chunk));
    await once(server, "spawn");
    connection = createMessageConnection(server.stdout, server.stdin);
    connection.listen();
    const capabilities = await connection.sendRequest<{ capabilities: { experimental: { sargaWorkflowVersion: number } } }>(
        "initialize", { processId: process.pid, capabilities: {}, workspaceFolders: [] });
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
        assert.ok(result.actions.some(action => action.id === "project.new"));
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

    await updateCourseDocument("textDocument/didOpen", source, {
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
        await updateCourseDocument("textDocument/didChange", next, {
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

function actions(selection: ActionContextSelection): Promise<ActionContextResult> {
    return requestWorkflow(connection, "sarga/actions/context", selection, ignoreDiagnostics);
}

async function assertOnlyOwningBuild(selection: ActionContextSelection): Promise<void> {
    const context = await actions(selection);
    assert.ok(context.actions.some(action => action.id === "build.owning-target"));
    assert.deepEqual(runEntries(context, selection, "run"), []);
    assert.deepEqual(runEntries(context, selection, "debug"), []);
}

async function updateCourseDocument(notification: string, source: ActionSource, update: object): Promise<void> {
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
