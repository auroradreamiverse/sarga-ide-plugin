import { strict as assert } from "node:assert";
import { access, appendFile, readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import * as vscode from "vscode";
import {
    assertQuickPickActions, assertSargaTreeItem, assertWorkbenchNotification, chooseDialogButton, chooseQuickPickItem, fillInputBox,
} from "./WorkbenchSelection";
import { verifyCreativeWorkflow } from "./verifyCreativeWorkflow";
import { verifySourceActions } from "./verifySourceActions";

export async function activate(): Promise<void> {
    const result = process.env.SARGA_TEST_AUTHORING_RESULT;
    if (!result) throw new Error("Missing isolated authoring test result path.");
    try {
        const [project, preparation, java, lotus] = vscode.workspace.workspaceFolders ?? [];
        const authored = process.env.SARGA_TEST_AUTHORED_SOURCE;
        const javaSource = process.env.SARGA_TEST_JAVA_SOURCE;
        const portFile = process.env.SARGA_TEST_EDITOR_PORT_FILE;
        const plugin = vscode.extensions.getExtension("auroradreamiverse.sarga-ide-plugin");
        assert.ok(project && preparation && java && authored && javaSource && portFile && plugin);
        await plugin.activate();
        await verifyProjectTree(project.uri, portFile);
        await verifyTargetInspection(project.uri);
        await verifyContextualActions(project.uri, vscode.Uri.file(authored), portFile);
        await verifyModuleScaffolding(project.uri, portFile);
        await verifyActionPreparation(project.uri, preparation.uri, portFile);
        await verifySourceActions(project.uri, vscode.Uri.file(javaSource), portFile);
        await verifySdkAuthoring(project.uri, vscode.Uri.file(authored), portFile);
        if (lotus) await verifyCreativeWorkflow(lotus.uri, portFile);
        await writeFile(result, JSON.stringify({ passed: true, creative: !!lotus }));
    } catch (failure) {
        const details = failure instanceof Error ? failure.stack ?? failure.message : String(failure);
        await writeFile(result, JSON.stringify({ passed: false, details }));
    } finally {
        await vscode.commands.executeCommand("workbench.action.quit");
    }
}

async function verifyProjectTree(project: vscode.Uri, portFile: string): Promise<void> {
    await vscode.commands.executeCommand("sarga.projects.focus");
    await assertSargaTreeItem(portFile, "SDK Authoring");
    await assertSargaTreeItem(portFile, "Root module");
    await assertSargaTreeItem(portFile, "main", true);
    for (const section of ["Pipelines", "Storyboards", "Assets", "Results", "Tests", "Active Runs"]) {
        await assertSargaTreeItem(portFile, section);
    }
    const pipeline = process.env.SARGA_TEST_TREE_PIPELINE;
    if (pipeline) {
        await assertSargaTreeItem(portFile, "Pipelines", true);
        await assertSargaTreeItem(portFile, pipeline);
    }
    await assert.rejects(access(join(project.fsPath, ".gradle")), { code: "ENOENT" });
}

async function verifyTargetInspection(project: vscode.Uri): Promise<void> {
    const unrelated = await vscode.workspace.openTextDocument({ language: "plaintext" });
    await vscode.window.showTextDocument(unrelated);
    const declaration = vscode.Uri.joinPath(project, "sarga.project.json");
    await vscode.commands.executeCommand("sarga.inspectTarget", declaration);
    const report = vscode.window.activeTextEditor?.document;
    assert.equal(report?.uri.scheme, "sarga-evidence");
    assert.ok(report);
    const text = report.getText();
    assert.ok(text.includes("Kotlin syntax"));
    assert.ok(text.includes(": · main"));
    assert.match(text, /SDK: sarga · [a-f0-9]{12,}/u);
    assert.ok(text.includes("JVM dependency: org.joml:joml:1.10.8 (runtime)"));
    const links = await vscode.commands.executeCommand<vscode.DocumentLink[]>("vscode.executeDocumentLinkProvider", report.uri);
    assert.ok(links.some(link => link.target?.toString() === declaration.toString()));
    await assert.rejects(access(join(project.fsPath, ".gradle")), { code: "ENOENT" });
}

async function verifyContextualActions(project: vscode.Uri, uri: vscode.Uri, portFile: string): Promise<void> {
    const document = await vscode.workspace.openTextDocument(uri);
    const editor = await vscode.window.showTextDocument(document);
    const call = document.positionAt(document.getText().lastIndexOf("shadeValue") + 1);
    editor.selection = new vscode.Selection(call, call);

    const resource = vscode.commands.executeCommand("sarga.resourceActions", project);
    await assertQuickPickActions(portFile, "Sarga Actions", ["New Sarga Project", "Inspect Target"], ["Go to Definition"]);
    await chooseQuickPickItem(portFile, "Sarga Actions", "Inspect Target");
    await resource;
    const targetView = vscode.window.activeTextEditor?.document;
    assert.equal(targetView?.uri.scheme, "sarga-evidence");
    assert.ok(targetView?.getText().includes(": · main"));

    const active = await vscode.window.showTextDocument(document);
    active.selection = new vscode.Selection(call, call);
    const contextual = vscode.commands.executeCommand("sarga.actions", uri);
    await assertQuickPickActions(portFile, "Sarga Actions", ["Build Owning Target", "Go to Definition"], ["New Sarga Project"]);
    await chooseQuickPickItem(portFile, "Sarga Actions", "Go to Definition");
    await contextual;
    assert.ok((vscode.window.activeTextEditor?.selection.start.line ?? call.line) < call.line);

    active.selection = new vscode.Selection(call, call);
    const stale = vscode.commands.executeCommand("sarga.actions", uri);
    await assertQuickPickActions(portFile, "Sarga Actions", ["Go to Definition"], ["Inspect Target"]);
    const changed = new vscode.Position(0, 0);
    active.selection = new vscode.Selection(changed, changed);
    await stale;
    assert.ok(active.selection.active.isEqual(changed));
}

async function verifyActionPreparation(authoring: vscode.Uri, project: vscode.Uri, portFile: string): Promise<void> {
    const unrelated = await vscode.workspace.openTextDocument(vscode.Uri.joinPath(authoring, "sarga.project.json"));
    await vscode.window.showTextDocument(unrelated);
    await resolveDependencies(project, portFile, "Cancel");
    await assert.rejects(access(join(project.fsPath, ".gradle")), { code: "ENOENT" });

    const build = join(project.fsPath, "build.gradle.kts");
    const original = await readFile(build, "utf8");
    const failure = "The selected fixture build script could not be configured.";
    try {
        await appendFile(build, `\nthrow GradleException("${failure}")\n`);
        await Promise.all([
            resolveDependencies(project, portFile, "Approve"),
            assertWorkbenchNotification(portFile, failure),
        ]);
    } finally {
        await writeFile(build, original);
    }
    await Promise.all([
        resolveDependencies(project, portFile, "Approve"),
        assertWorkbenchNotification(portFile, "Resolved Gradle dependencies for : · main."),
    ]);
    await assert.rejects(access(join(project.fsPath, "build", "sarga", "targets", "main", "compiled", "code.jar")), { code: "ENOENT" });
    await assert.rejects(access(join(authoring.fsPath, ".gradle")), { code: "ENOENT" });
}

async function resolveDependencies(project: vscode.Uri, portFile: string, approval: string): Promise<void> {
    const resolve = vscode.commands.executeCommand("sarga.resourceActions", project);
    await chooseQuickPickItem(portFile, "Sarga Actions", "Resolve Dependencies");
    await chooseDialogButton(portFile, "Resolve Gradle dependencies for the selected target?", approval);
    await resolve;
}

async function verifySdkAuthoring(project: vscode.Uri, uri: vscode.Uri, portFile: string): Promise<void> {
    const document = await vscode.workspace.openTextDocument(uri);
    const editor = await vscode.window.showTextDocument(document);
    const approve = chooseDialogButton(portFile, "Import the selected Sarga project?", "Approve");
    await Promise.all([approve, vscode.commands.executeCommand("sarga.importProject", project)]);
    const pick = chooseQuickPickItem(portFile, "Sarga target", ": · main");
    await Promise.all([pick, vscode.commands.executeCommand("sarga.selectTarget", uri)]);
    const source = editor.document.getText();
    const position = editor.document.positionAt(source.lastIndexOf("shadeValue") + 1);
    const deadline = Date.now() + 15_000;
    let labels: string[] = [];
    while (Date.now() < deadline) {
        const completions = await vscode.commands.executeCommand<vscode.CompletionList>(
            "vscode.executeCompletionItemProvider", uri, position,
        );
        labels = (completions?.items ?? []).map(item => typeof item.label === "string" ? item.label : item.label.label);
        if (labels.includes("shadeValue")) break;
        await delay(50);
    }
    assert.ok(labels.includes("shadeValue"),
        `Sarga suggestions for ${editor.document.languageId} were ${labels.slice(0, 20).join(", ")}`);
    const definitions = await vscode.commands.executeCommand<vscode.Location[]>(
        "vscode.executeDefinitionProvider", uri, position,
    );
    assert.ok(definitions.some(entry =>
        entry.uri.toString() === uri.toString() && entry.range.start.line < position.line,
    ));
    const hovers = await vscode.commands.executeCommand<vscode.Hover[]>("vscode.executeHoverProvider", uri, position);
    assert.ok(hovers.some(hover => hover.contents.some(content =>
        (typeof content === "string" ? content : content.value).includes("shadeValue"),
    )));
    const legend = await vscode.commands.executeCommand<vscode.SemanticTokensLegend>(
        "vscode.provideDocumentSemanticTokensLegend", uri,
    );
    const tokens = await vscode.commands.executeCommand<vscode.SemanticTokens>(
        "vscode.provideDocumentSemanticTokens", uri,
    );
    assert.ok(legend?.tokenTypes.includes("function"));
    assert.ok(tokens && tokens.data.length >= 5 && tokens.data.length % 5 === 0);
    await verifyUnsavedDiagnostics(editor, source);

}


async function verifyUnsavedDiagnostics(editor: vscode.TextEditor, saved: string): Promise<void> {
    const uri = editor.document.uri;
    const end = editor.document.positionAt(saved.length);
    assert.ok(await editor.edit(edit => edit.insert(end, "val previewExposure: Int = \"bright\"\n")));
    assert.ok(editor.document.isDirty);
    const invalid = () => vscode.languages.getDiagnostics(uri).some(item =>
        item.severity === vscode.DiagnosticSeverity.Error && item.range.start.line === end.line,
    );
    const deadline = Date.now() + 15_000;
    while (!invalid() && Date.now() < deadline) await delay(50);
    assert.ok(invalid(), "The SDK did not report the type error from the unsaved editor buffer.");
    const appended = new vscode.Range(end, editor.document.positionAt(editor.document.getText().length));
    assert.ok(await editor.edit(edit => edit.delete(appended)));
    assert.equal(editor.document.getText(), saved);
}

async function verifyModuleScaffolding(project: vscode.Uri, portFile: string): Promise<void> {
    const name = "lighting-previews";
    const module = join(project.fsPath, name);
    const settings = join(project.fsPath, "settings.gradle.kts");
    const previous = await readFile(settings, "utf8");

    await addModule(project, portFile, name, "Cancel");
    await assert.rejects(access(module), { code: "ENOENT" });
    assert.equal(await readFile(settings, "utf8"), previous);

    await addModule(project, portFile, name, "Approve");
    const registration = await readFile(settings, "utf8");
    assert.ok(registration.includes(`include(":${name}")`));
    const build = await readFile(join(module, "build.gradle.kts"), "utf8");
    assert.ok(build.includes("alias(libs.plugins.sarga)"));
    await vscode.commands.executeCommand("sarga.projects.focus");
    await assertSargaTreeItem(portFile, `:${name}`);

    const child = "shot-review";
    const moduleFolder = vscode.Uri.file(module);
    await addModule(moduleFolder, portFile, child, "Approve", "sarga.newSubmodule");
    await vscode.commands.executeCommand("sarga.projects.focus");
    await assertSargaTreeItem(portFile, `:${name}:${child}`);
    const exactModule = vscode.Uri.joinPath(moduleFolder, child);
    await vscode.commands.executeCommand("sarga.inspectTarget", exactModule);
    const report = vscode.window.activeTextEditor?.document;
    assert.equal(report?.uri.scheme, "sarga-evidence");
    assert.ok(report?.getText().includes(`:${name}:${child} · main`));
    assert.ok(report?.getText().includes(`:${name}:${child} · smoke`));
    assert.ok(report?.getText().includes("Kotlin syntax"));

    await verifyEmptyModules(project, portFile);
    await assertSargaTreeItem(portFile, `:${name}:${child}`);
    await assert.rejects(access(join(project.fsPath, ".gradle")), { code: "ENOENT" });
}

async function verifyEmptyModules(project: vscode.Uri, portFile: string): Promise<void> {
    await addModule(project, portFile, "empty-assets", "Approve", "sarga.newModule", "Empty module");
    const parent = vscode.Uri.joinPath(project, "empty-assets");
    await access(join(parent.fsPath, "build.gradle.kts"));
    await vscode.commands.executeCommand("sarga.projects.focus");
    await assertSargaTreeItem(portFile, ":empty-assets");

    await addModule(parent, portFile, "references", "Approve", "sarga.newSubmodule", "Empty submodule");
    await vscode.commands.executeCommand("sarga.projects.focus");
    await assertSargaTreeItem(portFile, ":empty-assets:references");
    const child = vscode.Uri.joinPath(parent, "references");
    await vscode.commands.executeCommand("sarga.inspectTarget", child);
    const report = vscode.window.activeTextEditor?.document;
    assert.equal(report?.uri.scheme, "sarga-evidence");
    assert.ok(report?.getText().includes("Kotlin syntax"));
    assert.ok(report?.getText().includes("No targets are declared for this selection."));
}

async function addModule(
    location: vscode.Uri, portFile: string, name: string, review: string, command = "sarga.newModule", starter = "model-test",
): Promise<void> {
    const create = vscode.commands.executeCommand(command, location);
    await chooseQuickPickItem(portFile, "Sarga starter", starter);
    await fillInputBox(portFile, "New Sarga module", name);
    await vscode.commands.executeCommand("workbench.action.acceptSelectedQuickOpenItem");
    await chooseDialogButton(portFile, "Apply the reviewed Sarga project files?", review);
    await create;
}
