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
import { chooseDialogButton, chooseQuickPickItem, dismissQuickInput } from "./WorkbenchSelection";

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
    await verifySourceProvenance(root, portFile, target, file, pipeline, receipt);
    await verifyComparisonKinds(root, portFile, target, receipt);
}

async function verifySourceProvenance(root: vscode.Uri, port: string, target: TargetRef, sourceFile: vscode.Uri,
    pipeline: ArtefactRef, receipt: ArtefactRef) {
    const workspace = target.workspace;
    const peer = vscode.Uri.joinPath(root, "BeaconLighting.sarga");
    const text = "val lighting = 12\n";
    await writeFile(peer.fsPath, text);
    const source = { uri: sourceFile.toString(), range: { start: 0, end: 6 } };
    const query = { target, source };
    const primary = { pipelineId: "bake-beacon", target, stageId: "material", graphRevision: "beacon-graph-v2", relation: "PRODUCER", receipt };
    const consumer = { pipelineId: "cast-light", target, stageId: "lighting", graphRevision: "lighting-graph", relation: "CONSUMER" };
    const unsupported = { code: "MISSING_LIGHT_GRAPH", severity: "warning", message: "Earlier lighting graph is unavailable." };
    const request = { method: "sarga/pipelines/sourceUses", input: { ...query, cursor: undefined },
        result: { items: [primary], next: "lighting-page", diagnostics: [] } };
    const next = { ...request, input: { ...query, cursor: "lighting-page" }, result: { items: [consumer], diagnostics: [unsupported] } };
    const record = { ref: { ...receipt, source: undefined }, entries: [], diagnostics: [], reconstructed: false,
        metadata: {}, sources: [sourceFile.toString(), peer.toString()], dependencyReceiptIds: [] };
    const open = { method: "sarga/artefacts/open", input: receipt, result: record };
    const sdk = sdkReviews(target, [
        { ...request, result: { items: [], diagnostics: [unsupported] } },
        request, { ...next, result: { ...next.result, next: "lighting-page" } },
        request, next,
        request, next,
        request, next,
        { method: "sarga/pipelines/discover", input: { target, term: consumer.pipelineId }, grantAction: "pipeline.discover",
            result: { items: [], revision: "updated-catalogue" } },
        { method: "sarga/artefacts/list", input: { target, stageId: undefined, cursor: undefined },
            result: { items: [], revision: "no-outputs" } },
        open, open, { ...open, result: { ...record, sources: [peer.toString()] } },
        { ...open, result: { ...record, ref: { ...record.ref, uri: "file://untrusted-host/share/beacon.blend" } } },
    ]);
    const views = new ReadOnlyViews();
    const creative = new VsCodeCreativeViews({ activeTarget: async () => target, workspaceFor: async () => workspace },
        sdk.requests, views);
    const published: ArtefactRef[] = [];
    const handlers = new Map(creative.contextualHandlers(async ref => { published.push(ref); }));
    const candidate = { label: "Bake Beacon", target, requiresGradlePreparation: false };
    const invoke = async (id: string, choice?: ContextualActionInvocation["candidate"]) => handlers.get(id)!({
        selection: { subject: { target } }, scope: { workspace },
        action: { id, label: id, candidates: [] }, candidate: choice,
    });
    const uses = { ...candidate, workflow: { sourcePipelines: query, artefacts: [], logUris: [] } };
    const exact = { ...candidate, evidence: { ref: receipt } };
    try {
        await assert.rejects(invoke("pipeline.source-uses", candidate), /producing or consuming source/u);
        await assert.rejects(invoke("pipeline.results", candidate), /exact registered Sarga pipeline/u);
        await assert.rejects(invoke("pipeline.view", { ...candidate, workflow: { artefacts: [], logUris: [], pipeline: {
            target, pipeline, inputs: [], registration: { id: "another-pipeline", name: "Another pipeline", revision: "other",
                runnable: false, ref: receipt },
        } } }), /exact registered Sarga pipeline/u);
        await invoke("pipeline.source-uses", uses);
        assert.match(vscode.window.activeTextEditor?.document.getText() ?? "", /no related pipelines/u);
        await assert.rejects(invoke("pipeline.source-uses", uses), /same source pipeline page twice/u);

        const cancel = invoke("pipeline.source-uses", uses);
        await dismissQuickInput(port, "Pipelines for the selected source");
        await cancel;
        const related = invoke("pipeline.source-uses", uses);
        await chooseQuickPickItem(port, "Pipelines for the selected source", primary.pipelineId);
        await related;
        assert.deepEqual(published, [receipt]);
        const missing = assert.rejects(invoke("pipeline.source-uses", uses), /cannot find the selected pipeline registration/u);
        await chooseQuickPickItem(port, "Pipelines for the selected source", consumer.pipelineId);
        await chooseDialogButton(port, "Read the SDK pipeline catalogue?", "Approve");
        await missing;
        await invoke("pipeline.results", { ...candidate, workflow: { artefacts: [], logUris: [], pipeline: {
            target, pipeline, inputs: [], registration: { id: "bake-beacon", name: "Bake Beacon", revision: "recipe-v1", runnable: true, ref: pipeline },
        } } });
        assert.match(vscode.window.activeTextEditor?.document.getText() ?? "", /no saved receipt lineage/u);
        const noSource = invoke("results.source", exact);
        await dismissQuickInput(port, "Producing source");
        await noSource;
        const selected = invoke("results.source", exact);
        await chooseQuickPickItem(port, "Producing source", peer.toString());
        await selected;
        assert.equal(vscode.window.activeTextEditor?.document.getText(), text);
        await invoke("results.source", exact);
        assert.equal(vscode.window.activeTextEditor?.document.uri.toString(), peer.toString());
        await assert.rejects(invoke("results.reveal", exact), /local file for this receipt/u);
        sdk.verify();
    } finally { views.dispose(); }
}

async function verifyComparisonKinds(root: vscode.Uri, port: string, target: TargetRef, ref: ArtefactRef) {
    const candidates = [
        { kind: "test", ref: { ...ref, format: "sarga-test-matrix", receiptId: "test-review" } },
        { kind: "package", ref: { ...ref, format: "sarga.unreal.package", receiptId: "package-review",
            launch: { entries: [":course-play"], roles: ["editor"], variant: "development", profile: "desktop" } } },
    ];
    const scenarios = candidates.map(({ kind, ref }) => {
        const prior = { ...ref, uri: vscode.Uri.joinPath(root, `previous-${kind}.json`).toString(),
            receiptId: `${kind}-prior`, identity: `${kind}-previous-digest` };
        const view = { ref, entries: [], diagnostics: [], sources: [], dependencyReceiptIds: [], metadata: {}, reconstructed: false };
        return { kind, ref, prior, view };
    });
    const sdk = sdkReviews(target, scenarios.flatMap(({ kind, ref, prior, view }) => [
        { method: "sarga/artefacts/open", input: ref, result: view },
        { method: "sarga/artefacts/list", input: { target, format: ref.format, cursor: undefined },
            result: { revision: `comparison-${kind}`, items: [{ ref: prior, metadata: { availability: "replaced" } }] } },
        { method: "sarga/tests/compare", input: { before: ref, after: prior, kind },
            result: { before: ref, after: prior, differences: { Result: `${kind} comparison displayed` }, diagnostics: [] } },
    ]));
    const views = new ReadOnlyViews();
    const creative = new VsCodeCreativeViews({ activeTarget: async () => target, workspaceFor: async () => target.workspace }, sdk.requests, views);
    try {
        for (const { kind, ref, prior } of scenarios) {
            const comparison = creative.inspectSaved(ref);
            await chooseQuickPickItem(port, "Inspect saved SDK receipt", "Compare saved results");
            await chooseQuickPickItem(port, "Compare Sarga results with", prior.receiptId!);
            await comparison;
            assert.match(vscode.window.activeTextEditor?.document.getText() ?? "", new RegExp(`${kind} comparison displayed`, "u"));
        }
        sdk.verify();
    } finally { views.dispose(); }
}
