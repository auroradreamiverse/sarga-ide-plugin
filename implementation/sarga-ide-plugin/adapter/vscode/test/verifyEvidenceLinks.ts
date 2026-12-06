import { strict as assert } from "node:assert";
import { writeFile } from "node:fs/promises";
import { join } from "node:path";
import * as vscode from "vscode";
import type { ContextualActionInvocation } from "../src/VsCodeContextualActions";
import { serverCommand } from "../src/PackagedServers";
import { ReadOnlyViews, escapeHtml } from "../src/ReadOnlyViews";
import type { ArtefactRef, TargetRef } from "../src/SargaProtocol";
import { VsCodeCreativeViews } from "../src/VsCodeCreativeViews";
import { sdkReviews } from "./SdkReviewFixture";
import { chooseQuickPickItem, dismissQuickInput } from "./WorkbenchSelection";

export async function verifyEvidenceLinks(context: vscode.ExtensionContext, root: vscode.Uri): Promise<void> {
    const file = vscode.Uri.joinPath(root, "scene outputs", "Course.blend");
    const lines = [
        `Project output ${file.toString()}`,
        "External file authority file://other-machine/share/Course.blend",
        "Other scheme https://example.invalid/course-output",
    ];
    const views = new ReadOnlyViews();
    try {
        await views.open("Reviewed native output", lines.join("\n"));
        const document = vscode.window.activeTextEditor?.document;
        assert.ok(document && document.uri.scheme === "sarga-evidence");
        const links = await vscode.commands.executeCommand<vscode.DocumentLink[]>("vscode.executeLinkProvider", document.uri);
        const output = links.find(link => link.target?.toString() === file.toString());
        assert.ok(output, "The reviewed local output should be navigable.");
        assert.equal(document.getText(output.range), file.toString());
        assert.equal(escapeHtml(`<Unreal> & "Blender" 'Course'`), "&lt;Unreal&gt; &amp; &quot;Blender&quot; &#39;Course&#39;");

        const home = process.env.JAVA_HOME;
        try {
            delete process.env.JAVA_HOME;
            const launch = serverCommand(context, "language-server", [file.fsPath]);
            assert.equal(launch.command, process.platform === "win32" ? "java.exe" : "java");
            assert.deepEqual(launch.args, ["-cp", context.asAbsolutePath(join("servers", "language-server", "lib", "*")),
                "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain", file.fsPath]);
        } finally {
            if (home !== undefined) process.env.JAVA_HOME = home;
        }
    } finally {
        await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
        views.dispose();
    }
}

export async function verifyScopedResults(root: vscode.Uri, portFile: string): Promise<void> {
    const target: TargetRef = {
        workspace: { id: "course-creative", root: root.toString(), revision: 1 },
        module: ":course", target: "content", graphFingerprint: "course-content-v1", sdk: "sarga", dialect: "KOTLIN",
    };
    const file = vscode.Uri.joinPath(root, "BeaconMaterial.sarga");
    const authored = "// Beacon material\nval colour = 5\n";
    await writeFile(file.fsPath, authored);
    const source = { uri: file.toString(), range: { start: authored.indexOf("colour"), end: authored.indexOf("colour") + 6 } };
    const pipeline: ArtefactRef = {
        target, uri: vscode.Uri.joinPath(root, "bake-beacon.sarga").toString(), format: "sarga-pipeline", identity: "bake-beacon-v1",
    };
    const receipt: ArtefactRef = {
        target, source, uri: vscode.Uri.joinPath(root, "BeaconMaterial.blend").toString(),
        receiptId: "beacon-material-current", format: "sarga.blender.workspace-blend", identity: "beacon-material-v2",
    };
    const prior = { ...receipt, uri: vscode.Uri.joinPath(root, "PreviousBeaconMaterial.blend").toString(),
        receiptId: "beacon-material-prior", identity: "beacon-material-v1" };
    const current = { ref: receipt, metadata: { availability: "current", pipelineRef: "bake-beacon", stageId: "material",
        producedOrReused: "reused", workflowGraphRevision: "beacon-graph-v2", workflowOutputId: "material-blend" } };
    const historical = { ref: prior, metadata: { ...current.metadata, availability: "replaced", workflowGraphRevision: "beacon-graph-v1" } };
    const unrelated = { ref: { ...receipt, receiptId: "unrelated-material" }, metadata: { ...current.metadata, pipelineRef: "bake-dock" } };
    const noGraph = { ref: { ...receipt, receiptId: "unknown-graph" }, metadata: { ...current.metadata, workflowGraphRevision: undefined } };
    const sourceReceipts = { target, source };
    const projectPage = { revision: "course-results", items: [current], next: "older-page", targetDiagnostics: [] };
    const projectRequest = { method: "sarga/artefacts/projectResults", input: { workspace: target.workspace, cursor: undefined }, result: projectPage };
    const opened = { ...current, entries: [], diagnostics: [], reconstructed: false, sources: [file.toString()], dependencyReceiptIds: [] };
    const sdk = sdkReviews(target, [
        projectRequest,
        { ...projectRequest, input: { workspace: target.workspace, cursor: "older-page" }, result: {
            ...projectPage, items: [historical], next: undefined,
            targetDiagnostics: [{ target, diagnostics: [{ code: "MISSING_LOG", severity: "warning", message: "Earlier log unavailable." }] }],
        } },
        { method: "sarga/artefacts/list", input: { ...sourceReceipts, cursor: undefined },
            result: { revision: "source-results", items: [current] } },
        { method: "sarga/artefacts/list", input: { target, stageId: "material", cursor: undefined },
            result: { revision: "stage-results", items: [current, historical, unrelated, noGraph] } },
        { method: "sarga/artefacts/open", input: receipt, result: opened },
        { method: "sarga/artefacts/open", input: receipt, result: opened },
        { method: "sarga/artefacts/list", input: { target, format: receipt.format, cursor: undefined },
            result: { revision: "comparison-choices", items: [current, historical] } },
        { method: "sarga/tests/compare", input: { before: receipt, after: prior, kind: "build" },
            result: { before: receipt, after: prior, differences: { digest: "beacon-material-v2 → beacon-material-v1" }, diagnostics: [] } },
    ]);
    const views = new ReadOnlyViews();
    const creative = new VsCodeCreativeViews({
        activeTarget: async () => target, workspaceFor: async () => target.workspace,
    }, sdk.requests, views);
    const openedReceipts: ArtefactRef[] = [];
    const handlers = new Map(creative.contextualHandlers(async ref => { openedReceipts.push(ref); }));
    const invoke = (id: string, candidate?: ContextualActionInvocation["candidate"]) => handlers.get(id)!({
        selection: { subject: { target } }, scope: { workspace: target.workspace },
        action: { id, label: id, candidates: [] }, candidate,
    });
    const choice = { target, label: target.target, requiresGradlePreparation: false };
    try {
        const project = invoke("results.project");
        await chooseQuickPickItem(portFile, "Sarga Results", "PreviousBeaconMaterial.blend");
        await project;
        const listing = vscode.window.activeTextEditor?.document.getText() ?? "";
        assert.ok(listing.includes("current") && listing.includes("replaced") && listing.includes("Earlier log unavailable."));
        const scoped = invoke("results.source", {
            ...choice, workflow: { sourceReceipts, artefacts: [], logUris: [] },
        });
        await chooseQuickPickItem(portFile, "Sarga Results", "BeaconMaterial.blend");
        await scoped;
        const stage = invoke("pipeline.results", {
            ...choice, workflow: { artefacts: [], logUris: [], pipeline: {
                target, pipeline, inputs: [], stageId: "material", graphRevision: "beacon-graph-v2",
                registration: { id: "bake-beacon", name: "Bake Beacon", ref: pipeline, revision: "recipe-v1", runnable: true },
            } },
        });
        await dismissQuickInput(portFile, "Sarga Results");
        await stage;
        const stageListing = vscode.window.activeTextEditor?.document.getText() ?? "";
        assert.ok(stageListing.includes("beacon-material-current") && !stageListing.includes("unrelated-material"));
        assert.ok(stageListing.includes("Selected graph · beacon-graph-v2") && stageListing.includes("material-blend"));
        assert.ok(stageListing.includes("do not report a graph revision") && !stageListing.includes("unknown-graph"));
        assert.ok(!stageListing.includes("beacon-material-prior"));
        assert.deepEqual(openedReceipts, [prior, receipt]);

        await invoke("results.source", { ...choice, evidence: { ref: receipt } });
        const editor = vscode.window.activeTextEditor;
        assert.equal(editor?.document.uri.toString(), file.toString());
        assert.equal(editor?.document.getText(editor.selection), "colour");

        const comparison = creative.inspectSaved(receipt);
        await chooseQuickPickItem(portFile, "Inspect saved SDK receipt", "Compare saved results");
        await chooseQuickPickItem(portFile, "Compare Sarga results with", "PreviousBeaconMaterial.blend");
        await comparison;
        assert.ok(vscode.window.activeTextEditor?.document.getText().includes("beacon-material-v2 → beacon-material-v1"));
        sdk.verify();
    } finally {
        await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
        views.dispose();
    }
}
