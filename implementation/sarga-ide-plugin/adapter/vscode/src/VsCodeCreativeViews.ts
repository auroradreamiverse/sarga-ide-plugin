import type { PresentationBoardRef } from "./CreativeProtocol";
import { createHash } from "node:crypto";
import { basename, isAbsolute, resolve } from "node:path";
import { isDeepStrictEqual } from "node:util";
import * as vscode from "vscode";
import type {
    ActionContextSelection, ContextualActionCandidate, PipelineSelection, PipelineSourceFormat, PipelineSourceSelection, SourceSpan,
} from "./ActionContextProtocol";
import { linkedUnrealAssetPipeline, nativeAssetStages } from "./AssetPipeline";
import { readProjectArtefacts, readSavedArtefacts, readScopedArtefacts } from "./SavedArtefacts";
import type { ArtefactQuery } from "./SavedArtefacts";
import {
    ArtefactView, AssetRecipe, AssetView, MediaHandoffPlan, MediaRenderChoice, MediaRequest, MediaView, SavedMediaFrame,
    PipelineEntry, PipelineGraph, PipelineRun, PipelineSlot, RenderResult, SourcePipelineUsePage, StoryboardAction, StoryboardView,
} from "./CreativeProtocol";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import { ArtefactRef, ArtefactSummary, ComparisonView, Diagnostic, Page, ProjectSnapshot, TargetRef, WorkspaceRef } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { StoryboardPlayback } from "./StoryboardPlayback";
import type { ContextualActionHandler } from "./VsCodeContextualActions";
import { VsCodeProjectActions } from "./VsCodeProjectActions";
import { VsCodePresentationGallery } from "./VsCodePresentationGallery";
import { owningProjectModule, projectModuleRoots } from "./VsCodeSourceFeatures";

interface PipelineDefinitionQuery {
    readonly workspace: WorkspaceRef;
    readonly source: PipelineSourceSelection;
}

interface PipelineConversionSelection extends PipelineDefinitionQuery {
    readonly format: PipelineSourceFormat;
    readonly output: string;
}

interface PipelineConversionReview {
    readonly selection: PipelineConversionSelection;
    readonly sdk: string;
    readonly approvalFingerprint: string;
}

interface StoryboardGalleryPage extends Page<StoryboardView> {
    readonly targetDiagnostics: readonly { readonly target: TargetRef; readonly diagnostics: readonly Diagnostic[] }[];
}

type OpenActions = (selection: ActionContextSelection) => Promise<void>;
type PipelineStageChoice = { readonly label: string; readonly stageId?: string; readonly anchorSlot?: string };

export class VsCodeCreativeViews {
    private readonly playback?: StoryboardPlayback;
    private readonly presentation: VsCodePresentationGallery;

    constructor(
        private readonly projects: Pick<VsCodeProjectActions, "activeTarget" | "workspaceFor">,
        private readonly requests: Pick<SargaRequests, "command" | "read" | "run">,
        private readonly views: ReadOnlyViews,
        extensionUri?: vscode.Uri,
        ensurePresentation?: (root: string) => Promise<void>,
    ) {
        this.presentation = new VsCodePresentationGallery(requests, views, ensurePresentation);
        if (extensionUri) this.playback = new StoryboardPlayback(requests, views,
            vscode.Uri.joinPath(extensionUri, "out", "src", "webview", "storyboard-player.js"));
    }

    bind(openActions?: OpenActions): vscode.Disposable[] {
        return [
            this.requests.command("sarga.inspectArtefact", location => this.inspect(location)),
            this.requests.command("sarga.file.inspect", location => this.inspectFile(location)),
            this.requests.command("sarga.viewPipeline", location => this.pipeline(location, false)),
            this.requests.command("sarga.runPipeline", location => this.pipeline(location, true)),
            this.requests.command("sarga.inspectAsset", location => this.asset(location, false)),
            this.requests.command("sarga.convertAsset", location => this.asset(location, true)),
            this.requests.command("sarga.openStoryboard", location => this.storyboard(location, false)),
            this.requests.command("sarga.openStoryboardSource", location => this.storyboardSource(location, openActions)),
            this.requests.command("sarga.runStoryboard", location => this.storyboard(location, true)),
            this.requests.command("sarga.previewMedia", location => this.media(location, false)),
            this.requests.command("sarga.renderMedia", location => this.media(location, true)),
            this.requests.command("sarga.openNative", location => this.openNative(location)),
        ];
    }

    async workspaceStoryboards(workspace: WorkspaceRef, token: vscode.CancellationToken): Promise<readonly StoryboardView[]> {
        return this.presentation.catalogue(workspace, token);
    }

    async openProjectBoard(ref: PresentationBoardRef): Promise<void> {
        return this.presentation.openPlayer(ref);
    }

    async inspectProjectArtefact(ref: ArtefactRef): Promise<void> {
        const view = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
        const title = artefactName(view.ref);
        await this.views.open(title, summary(view.ref, view.metadata, view.diagnostics,
            view.representation ?? "", view.entries));
    }

    private async inspectFile(location: unknown): Promise<void> {
        const resource = location instanceof vscode.Uri ? location : vscode.window.activeTextEditor?.document.uri;
        if (!resource || resource.scheme !== "file" || resource.authority) throw new Error("Select a local Sarga asset or output.");
        const workspace = await this.projects.workspaceFor(resource, "sdk");
        if (!workspace) throw new Error("Open the Sarga project that owns the selected file.");
        const isSelectedFile = (ref: ArtefactRef) => {
            const uri = vscode.Uri.parse(ref.uri);
            return uri.scheme === "file" && !uri.authority && resolve(uri.fsPath) === resolve(resource.fsPath);
        };
        const { receipts } = await readProjectArtefacts(this.requests, workspace);
        const outputs = receipts.map(row => row.ref).filter(isSelectedFile);
        if (outputs.length) {
            const output = await this.chooseFileReference(outputs);
            if (output) await this.inspectProjectArtefact(output);
            return;
        }
        const project = await this.requests.read<ProjectSnapshot>("sarga/project/current", workspace);
        const module = await owningProjectModule(resource, projectModuleRoots(project)) ?? ":";
        const assets: ArtefactRef[] = [];
        for (const { ref } of project.targets.filter(target => target.ref.module === module && target.capabilities.available.includes("assets.search"))) {
            const seen = new Set<string>();
            let revision: string | undefined;
            let cursor: string | undefined;
            do {
                const page: Page<AssetView> = await this.requests.read("sarga/assets/search", {
                    target: ref, text: basename(resource.fsPath), locations: [], cursor,
                });
                revision ??= page.revision;
                if (revision !== page.revision || (page.next && seen.has(page.next))) {
                    throw new Error("The asset inventory changed. Select the file again.");
                }
                assets.push(...page.items.map(row => row.asset).filter(isSelectedFile));
                cursor = page.next ?? undefined;
                if (cursor) seen.add(cursor);
            } while (cursor);
        }
        const asset = await this.chooseFileReference(assets);
        if (asset) await this.viewAsset(asset, "Sarga asset", false);
        else if (!assets.length) void vscode.window.showInformationMessage("Sarga has no asset or saved output for the selected file.");
    }

    private async chooseFileReference(refs: readonly ArtefactRef[]): Promise<ArtefactRef | undefined> {
        const unique = [...new Map(refs.map(ref => [JSON.stringify([ref.target, ref.receiptId, ref.identity]), ref])).values()];
        if (unique.length <= 1) return unique[0];
        return (await vscode.window.showQuickPick(unique.map(ref => ({
            label: artefactName(ref), description: ref.target?.target, detail: ref.receiptId ?? ref.identity, ref,
        })), { title: "Select the exact version" }))?.ref;
    }

    async openWorkspaceStoryboards(root: vscode.Uri): Promise<void> {
        await this.presentation.openWorkspace(root);
    }

    contextualHandlers(open: (ref: ArtefactRef) => Promise<void>, openActions?: OpenActions): [string, ContextualActionHandler][] {
        return [
            ["results.project", ({ scope, candidate }) => this.openResults(scope.workspace, candidate?.target, open)],
            ["results.source", ({ candidate }) => {
                const source = candidate?.workflow?.sourceReceipts;
                return source ? this.scopedResults("Results from this source", source, open)
                    : this.producingSource(savedResult(candidate));
            }],
            ["pipeline.results", ({ candidate }) => this.pipelineResults(candidate?.workflow?.pipeline, open)],
            ["pipeline.view", ({ candidate }) => this.contextualPipeline(candidate, false, openActions)],
            ["pipeline.run", ({ candidate }) => this.contextualPipeline(candidate, true)],
            ["pipeline.run-stage", ({ candidate }) => this.contextualPipeline(candidate, true)],
            ["pipeline.source-uses", ({ candidate }) => this.sourcePipelines(candidate, open, openActions)],
            ["storyboard.gallery", ({ scope, candidate }) => {
                const presentation = candidate?.workflow?.presentationWorkspace;
                if (presentation) return this.presentation.browse(presentation, false, undefined, open,
                    () => this.projects.activeTarget(vscode.Uri.parse(presentation.root)));
                return this.storyboardGallery(scope.workspace, candidate?.target, scope.source, openActions);
            }],
            ["storyboard.open-board", ({ candidate }) => {
                const board = candidate?.workflow?.presentationBoard;
                if (!board) throw new Error("Select the exact Presentation board.");
                return this.presentation.open(board, false, open,
                    () => this.projects.activeTarget(vscode.Uri.parse(board.session.workspace.root)));
            }],
            ["storyboard.open", ({ candidate }) => this.openStoryboardEntry(savedResult(candidate), undefined, openActions)],
            ["storyboard.open-shot", ({ candidate }) => {
                const shotId = candidate?.evidence?.shotId;
                if (!shotId) throw new Error("Select the exact shot to open.");
                return this.openStoryboardEntry(savedResult(candidate), shotId, openActions);
            }],
            ["storyboard.produce", ({ candidate }) => this.contextualStoryboardProduction(candidate, open)],
            ["storyboard.timeline", ({ candidate }) => this.openStoryboardPlayback(savedResult(candidate), candidate?.evidence?.shotId, false)],
            ["storyboard.saved-media", ({ candidate }) => this.openStoryboardPlayback(savedResult(candidate), candidate?.evidence?.shotId, true)],
            ["pipeline.open-definition", ({ candidate }) => this.inspectDefinition(pipelineDefinition(candidate))],
            ["pipeline.validate", ({ candidate }) => this.validateDefinition(pipelineDefinition(candidate))],
            ["pipeline.convert", ({ candidate }) => this.convertDefinition(pipelineDefinition(candidate), candidate?.workflow?.pipelineFormat)],
            ["asset.browse", ({ candidate }) => this.browseAssets(selectedTarget(candidate), false)],
            ["asset.inspect", ({ candidate }) => this.viewAsset(savedResult(candidate), "Sarga asset", false)],
            ["asset.preview", ({ candidate }) => this.viewAsset(savedResult(candidate), "Sarga asset preview", true)],
            ["asset.dependencies", ({ candidate }) => this.viewAsset(savedResult(candidate), "Sarga asset dependencies", false)],
            ["asset.source", ({ candidate }) => this.assetSource(savedResult(candidate))],
            ["asset.open-native", ({ candidate }) => this.openNativeAsset(selectedTarget(candidate), savedResult(candidate))],
            ...["import", "reimport", "convert"].map(action => [
                `asset.${action}`, ({ candidate }) => this.contextualAsset(candidate, action),
            ] as [string, ContextualActionHandler]),
            ["results.reveal", ({ candidate }) => this.reveal(savedResult(candidate))],
            ["results.preview", ({ candidate }) => this.previewMedia(savedMedia(candidate))],
            ["results.render", ({ candidate }) => this.renderMedia(savedMedia(candidate))],
            ["results.open-native", ({ candidate }) => {
                const selection = candidate?.evidence?.nativeMedia;
                if (!selection?.source.target) throw new Error("Select the exact verified native media receipt.");
                return this.openNativeMedia(selection.source.target, selection.source, selection.frame, candidate?.evidence?.nativeTool);
            }],
        ];
    }

    private async inspectDefinition(query: PipelineDefinitionQuery): Promise<void> {
        const inspected = await this.requests.read<{ text: string }>("sarga/pipelines/inspectSource", query);
        await this.views.open("Sarga pipeline definition", inspected.text);
    }

    private async validateDefinition(query: PipelineDefinitionQuery): Promise<void> {
        let messages: string[];
        try {
            const issues = await this.requests.read<readonly Diagnostic[]>("sarga/pipelines/validateSource", query);
            messages = issues.length ? issues.map(item => `${item.code}: ${item.message}`) : ["Definition valid."];
        } catch (failure) {
            messages = [failure instanceof Error ? failure.message : String(failure)];
        }
        await this.views.open("Sarga pipeline validation", [query.source.uri, ...messages].join("\n"));
    }

    private async convertDefinition(query: PipelineDefinitionQuery, format: PipelineSourceFormat | undefined): Promise<void> {
        if (format !== "YAML" && format !== "SARGA") throw new Error("Select a pipeline format offered by the SDK.");
        const original = vscode.Uri.parse(query.source.uri).fsPath;
        const output = await vscode.window.showInputBox({
            title: "Converted pipeline path",
            value: original.replace(/\.[^.]+$/u, "") + `-converted.${format.toLowerCase()}`,
            prompt: "Enter the absolute path for the converted definition.",
            validateInput: path => !isAbsolute(path) || resolve(path) === original ? "Choose an absolute path distinct from the source." : undefined,
        });
        if (output === undefined) return;
        const destination = vscode.Uri.file(resolve(output));
        const originalOutput = await existingPipelineOutput(destination);
        const selection: PipelineConversionSelection = { ...query, format, output: destination.toString() };
        const review = await this.requests.read<PipelineConversionReview>("sarga/pipelines/previewConversion", selection);
        if (!isDeepStrictEqual(review.selection, selection)) throw new Error("Sarga returned a review for another conversion.");
        const detail = [
            `Source · ${review.selection.source.uri}`,
            `Source SHA-256 · ${review.selection.source.contentDigest}`,
            `Output · ${review.selection.output}`,
            `Format · ${review.selection.format.toLowerCase()}`,
            `SDK · ${review.sdk}`,
        ].join("\n");
        const grant = await reviewGrant(review.selection.workspace, "pipeline.convert", review.approvalFingerprint,
            originalOutput ? "Replace the existing pipeline output?" : "Convert this saved pipeline definition?", detail);
        if (!grant) return;
        if (await existingPipelineOutput(destination) !== originalOutput) {
            throw new Error("The conversion destination changed during review. Select it again.");
        }
        const converted = await this.requests.read<ArtefactRef>("sarga/pipelines/convertSource", { selection: review, grant });
        await this.views.open("Sarga converted pipeline", `${converted.uri}\nSHA-256 · ${converted.identity}`);
    }

    private async openResults(workspace: WorkspaceRef | undefined, target: TargetRef | undefined,
        open: (ref: ArtefactRef) => Promise<void>): Promise<void> {
        if (target) return this.scopedResults("Sarga target results", { target }, open);
        if (!workspace) throw new Error("Select the current Sarga project.");
        const { receipts, diagnostics } = await readProjectArtefacts(this.requests, workspace);
        await this.presentResults("Sarga project results", receipts, open, diagnostics);
    }

    private async pipelineResults(selection: PipelineSelection | undefined, open: (ref: ArtefactRef) => Promise<void>): Promise<void> {
        if (!selection?.registration) throw new Error("Select an exact registered Sarga pipeline.");
        const { target, stageId, graphRevision, registration } = selection;
        const rows = await readScopedArtefacts(this.requests, { target, stageId });
        const owned = rows.filter(({ metadata }) => metadata.pipelineRef === registration.id &&
            (!stageId || metadata.stageId === stageId));
        const results = owned.filter(({ metadata }) => !graphRevision || metadata.workflowGraphRevision === graphRevision);
        const notes: string[] = [];
        if (graphRevision) notes.push(`Selected graph · ${graphRevision}`);
        if (owned.some(({ metadata }) => !metadata.workflowGraphRevision)) {
            notes.push("Some receipts for this pipeline do not report a graph revision.");
        }
        if (results.some(({ metadata }) => !metadata.stageId || !metadata.workflowOutputId)) {
            notes.push("Some receipts do not report a producing stage or its output.");
        }
        if (!results.length) notes.push("Sarga returned no saved receipt lineage for the selected pipeline and graph.");
        await this.presentResults(stageId ? `Results for ${stageId}` : `Results for ${registration.name}`, results, open, notes);
    }

    private async scopedResults(title: string, query: ArtefactQuery, open: (ref: ArtefactRef) => Promise<void>): Promise<void> {
        await this.presentResults(title, await readScopedArtefacts(this.requests, query), open);
    }

    private async presentResults(title: string, rows: readonly ArtefactSummary[], open: (ref: ArtefactRef) => Promise<void>,
        diagnostics: readonly string[] = []): Promise<void> {
        const groups = new Map<string, ArtefactSummary[]>();
        for (const row of rows) {
            const state = row.metadata.availability ?? "Availability unreported";
            const group = groups.get(state) ?? [];
            group.push(row);
            groups.set(state, group);
        }
        const ordered = [...groups].sort(([left], [right]) => left === "current" ? -1 : right === "current" ? 1 : left.localeCompare(right));
        const text = ordered.flatMap(([state, results]) => [state, ...results.flatMap(({ ref, metadata }) => [
            [ref.target?.module, ref.target?.target, metadata.workflowGraphRevision, metadata.stageId, metadata.workflowOutputId,
                metadata.producedOrReused, ref.format, ref.receiptId].filter(Boolean).join(" · "),
            ref.uri,
        ]), ""]);
        await this.views.open(title, [...text, ...diagnostics, ...(rows.length ? [] : ["Sarga returned no results for this selection."])].join("\n"));
        if (!rows.length) return;
        const selected = await vscode.window.showQuickPick(ordered.flatMap(([state, results]) => [
            { label: state, kind: vscode.QuickPickItemKind.Separator },
            ...results.map(({ ref, metadata }) => ({
                label: artefactName(ref),
                description: [ref.target?.module, ref.target?.target, metadata.stageId, metadata.workflowOutputId,
                    metadata.producedOrReused].filter(Boolean).join(" · "),
                detail: ref.receiptId ?? ref.identity, ref,
            })),
        ]), { title: "Sarga Results", matchOnDetail: true });
        if (selected && "ref" in selected) await open(selected.ref);
    }

    private async producingSource(ref: ArtefactRef): Promise<void> {
        const view = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
        const location = view.ref.source;
        const uri = location?.uri ?? (view.sources.length === 1 ? view.sources[0] :
            await vscode.window.showQuickPick([...view.sources], { title: "Producing source" }));
        if (uri) await this.views.openSource(uri, location);
    }

    private async reveal(ref: ArtefactRef): Promise<void> {
        const view = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
        const uri = vscode.Uri.parse(view.ref.uri);
        if (uri.scheme !== "file" || uri.authority) throw new Error("Sarga did not report a local file for this receipt.");
        await vscode.commands.executeCommand("revealFileInOS", uri);
    }

    private async inspect(location: unknown): Promise<void> {
        if (location instanceof vscode.Uri) {
            const workspace = await this.projects.workspaceFor(location);
            if (workspace) return this.openResults(workspace, undefined, ref => this.inspectProjectArtefact(ref));
        }
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const choices = await readSavedArtefacts(this.requests, target);
        const selected = await vscode.window.showQuickPick(choices.map(view => ({
            ...option(view.ref),
            label: vscode.Uri.parse(view.ref.uri).path.replace(/\/$/, "").split("/").pop() || view.ref.format,
            description: [view.ref.format, view.metadata.availability, view.metadata.stageId].filter(Boolean).join(" · "),
            detail: [view.metadata.pipelineRef, view.ref.receiptId].filter(Boolean).join(" · "),
        })), { title: "Saved Sarga artefact" });
        if (!selected) return;
        await this.inspectSaved(selected.ref, choices.map(choice => choice.ref));
    }

    async inspectSaved(ref: ArtefactRef, inventory: readonly ArtefactRef[] = [ref]): Promise<void> {
        const view = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
        const heading = view.metadata.nativeKind ?? (view.reconstructed ? "Sarga reconstructed view" : "Sarga saved artefact");
        const provenance = [
            ...view.sources.map(source => `Source · ${source}`),
            ...view.dependencyReceiptIds.map(receipt => `Input receipt · ${receipt}`),
        ];
        await this.views.open(heading, summary(view.ref, view.metadata, view.diagnostics,
            [...provenance, view.representation ?? ""].join("\n"), view.entries), !!view.ref.receiptId);
        if (view.ref.receiptId) await this.projectArtefact(view, inventory);
    }

    private async projectArtefact(artefact: ArtefactView, inventory: readonly ArtefactRef[]): Promise<void> {
        const ref = artefact.ref;
        const kinds = [
            { label: "Native inventory", projectionKind: "nativeInventory" },
            { label: "Preview capabilities", projectionKind: "previewCapabilities" },
        ];
        if (["sarga-plan", "compiled-plan", "sarga-plan-archive"].includes(ref.format)) {
            kinds.unshift({ label: "Plan declarations", projectionKind: "planDeclarations" });
        }
        if (["jvm-class-archive", "sarga-plan-archive"].includes(ref.format)) {
            kinds.unshift({ label: "Public JVM API", projectionKind: "jvmApi" });
        }
        if (artefact.entries.length) kinds.unshift({ label: "Open related package output", projectionKind: "related" });
        if (ref.target) kinds.push({ label: "Compare saved results", projectionKind: "compare" });
        const selected = await vscode.window.showQuickPick(kinds, { title: "Inspect saved SDK receipt", ignoreFocusOut: true });
        if (!selected) return;
        if (selected.projectionKind === "compare") return this.compareResults(ref);
        if (selected.projectionKind === "related") {
            const output = await vscode.window.showQuickPick(artefact.entries.map(item => ({
                label: vscode.Uri.parse(item.uri).path.replace(/\/$/, "").split("/").pop() || item.format,
                description: item.format, detail: item.receiptId, ref: item,
            })), { title: "Related package output", ignoreFocusOut: true });
            if (output) await this.openProjectedReceipt(output.label, output.ref);
            return;
        }
        let cursor: string | undefined;
        let revision: string | undefined;
        const seen = new Set<string>();
        do {
            const result = await this.requests.read<ArtefactView>("sarga/artefacts/project", {
                ref, kind: selected.projectionKind, version: 1, cursor,
            });
            const view = result.projection;
            if (!view) {
                await this.views.open(selected.label, summary(result.ref, result.metadata, result.diagnostics));
                return;
            }
            revision ??= view.revision;
            if (view.revision !== revision || (view.nextCursor && seen.has(view.nextCursor))) {
                throw new Error("The projected receipt changed. Open the selection again.");
            }
            if (view.nextCursor) seen.add(view.nextCursor);
            await this.views.open(selected.label, JSON.stringify(view, null, 2), true);
            const linked = view.items.flatMap(item => {
                const child = inventory.find(row => row.receiptId === item.relatedReceiptId &&
                    (!item.digest || row.identity === item.digest));
                return child && child.receiptId !== ref.receiptId ? [{ label: `Open ${item.id}`, ref: child }] : [];
            });
            const options: Array<{ label: string; ref?: ArtefactRef; cursor?: string }> = linked;
            if (view.nextCursor) options.unshift({ label: "Next page", cursor: view.nextCursor });
            const next = options.length
                ? await vscode.window.showQuickPick(options, { title: "SDK projection", ignoreFocusOut: true })
                : undefined;
            if (next?.ref) await this.openProjectedReceipt(next.label, next.ref);
            cursor = next?.cursor;
        } while (cursor);
    }

    private async compareResults(before: ArtefactRef): Promise<void> {
        if (!before.target) throw new Error("Select an output with its original Sarga target.");
        const rows = await readSavedArtefacts(this.requests, before.target, before.format);
        const matches = rows.map(row => row.ref).filter(ref => ref.receiptId && ref.receiptId !== before.receiptId);
        if (!matches.length) throw new Error("No other receipt of this format is available for the selected target.");
        const after = (await vscode.window.showQuickPick(matches.map(ref => ({
            label: artefactName(ref), description: ref.format, detail: ref.receiptId, ref,
        })), { title: "Compare Sarga results with" }))?.ref;
        if (!after) return;
        const kind = before.format.startsWith("sarga-test-") ? "test" : before.launch ? "package" : "build";
        const result = await this.requests.read<ComparisonView>("sarga/tests/compare", { before, after, kind });
        await this.views.open("Sarga result comparison", summary(before, result.differences, result.diagnostics,
            `Compared receipt · ${after.receiptId}\n${after.uri}`));
    }

    private async openProjectedReceipt(title: string, ref: ArtefactRef): Promise<void> {
        const child = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
        await this.views.open(title, summary(child.ref, child.metadata, child.diagnostics, child.representation, child.entries));
    }

    private async pipeline(location: unknown, run: boolean): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (target) await this.openPipeline(target, run);
    }

    private async contextualPipeline(candidate: ContextualActionCandidate | undefined, run: boolean,
        openActions?: OpenActions): Promise<void> {
        const selection = candidate?.workflow?.pipeline;
        if (!selection) return this.openPipeline(selectedTarget(candidate), run, undefined, openActions);
        const { registration } = selection;
        if (!registration || !isDeepStrictEqual(registration.ref, selection.pipeline)) {
            throw new Error("Select the exact registered Sarga pipeline.");
        }
        await this.openPipelineGraph(selection, registration, run, undefined, true, openActions);
    }

    private async sourcePipelines(candidate: ContextualActionCandidate | undefined,
        open: (ref: ArtefactRef) => Promise<void>, openActions?: OpenActions): Promise<void> {
        const query = candidate?.workflow?.sourcePipelines;
        if (!query) throw new Error("Select the producing or consuming source for this pipeline.");
        const items: SourcePipelineUsePage["items"][number][] = [];
        const diagnostics: Diagnostic[] = [];
        const seen = new Set<string>();
        let cursor = query.cursor;
        do {
            if (cursor && seen.has(cursor)) throw new Error("Sarga returned the same source pipeline page twice.");
            if (cursor) seen.add(cursor);
            const page = await this.requests.read<SourcePipelineUsePage>("sarga/pipelines/sourceUses", { ...query, cursor });
            items.push(...page.items);
            diagnostics.push(...page.diagnostics);
            cursor = page.next;
        } while (cursor);
        const choices = items.map(use => ({
            label: use.pipelineId, description: [use.relation.toLowerCase(), use.stageId].filter(Boolean).join(" · "),
            detail: use.graphRevision, use,
        }));
        await this.views.open("Sarga source pipeline uses", [
            query.source.uri,
            ...choices.map(item => [item.label, item.description, item.detail].filter(Boolean).join(" · ")),
            ...diagnostics.map(issue => `${issue.code}: ${issue.message}`),
            ...(choices.length ? [] : ["Sarga reported no related pipelines for this source selection."]),
        ].join("\n"));
        if (!choices.length) return;
        const selected = (await vscode.window.showQuickPick(choices, { title: "Pipelines for the selected source" }))?.use;
        if (!selected) return;
        if (selected.receipt) return open(selected.receipt);
        await this.openPipeline(selected.target, false, undefined, openActions, selected.pipelineId);
    }

    private async openPipeline(target: TargetRef, run: boolean, asset?: AssetView, openActions?: OpenActions,
        pipelineId = asset?.metadata.pipelineRef): Promise<void> {
        const discover = await reviewGrant(target.workspace, "pipeline.discover", target.graphFingerprint,
            "Read the SDK pipeline catalogue?", target.target);
        if (!discover) return;
        const page = await this.requests.read<Page<PipelineEntry>>("sarga/pipelines/discover", { target, term: pipelineId, grant: discover });
        const entry = pipelineId ? page.items.find(item => item.id === pipelineId) :
            (await vscode.window.showQuickPick(page.items.filter(item => item.ref).map(entry => ({
                label: entry.name, description: entry.id, detail: entry.revision, entry,
            })), { title: "Sarga pipeline" }))?.entry;
        if (pipelineId && !entry?.ref) throw new Error("The current SDK cannot find the selected pipeline registration.");
        if (!entry?.ref) return;
        await this.openPipelineGraph({ target, pipeline: entry.ref, registration: entry, inputs: [] }, entry, run, asset, false, openActions);
    }

    private async openPipelineGraph(request: PipelineSelection, entry: PipelineEntry, run: boolean, asset: AssetView | undefined,
        pinned: boolean, openActions?: OpenActions): Promise<void> {
        const { target } = request;
        const inspect = await reviewGrant(target.workspace, "pipeline.inspect", target.graphFingerprint,
            "Open the selected pipeline graph?", `${entry.id}\n${request.pipeline.identity}`);
        if (!inspect) return;
        const selection = { ...request, grant: inspect };
        const graph = await this.requests.read<PipelineGraph>("sarga/pipelines/graph", selection);
        const selectedStage = request.stageId ? graph.nodes.find(node => node.id === request.stageId) : undefined;
        if ((request.graphRevision && graph.revision !== request.graphRevision) || (request.stageId && !selectedStage)) {
            throw new Error("The selected graph or stage changed. Open the current pipeline again.");
        }
        this.views.panel(selectedStage?.label ?? entry.name, () => pipelineMarkup(graph, selectedStage?.id), undefined, run || !!openActions);
        if (!run) {
            if (openActions && graph.resolved && graph.pipeline && !selectedStage) {
                const stage = await vscode.window.showQuickPick(graph.nodes.map(node => ({ label: node.label, description: node.id, node })),
                    { title: "Pipeline stage actions", ignoreFocusOut: true });
                if (stage) await openActions({
                    workspace: target.workspace, subject: { workflow: { pipeline: {
                        request: { ...request, grant: undefined, stageId: stage.node.id, graphRevision: graph.revision }, graph,
                    } } },
                });
            }
            return;
        }
        if (!entry.runnable) throw new Error("The selected SDK registration has no runnable pipeline.");
        const candidates: PipelineStageChoice[] =
            asset ? nativeAssetStages(asset, graph) : [
                { label: "Whole pipeline" },
                ...(graph.inputRevision ? graph.nodes.map(node => ({ label: node.label, stageId: node.id })) : []),
            ];
        if (asset && !candidates.length) throw new Error("The selected receipt has no current Unreal import or reimport stage.");
        const stage: PipelineStageChoice | undefined = pinned
            ? { label: selectedStage?.label ?? "Whole pipeline", stageId: selectedStage?.id }
            : await vscode.window.showQuickPick(candidates, {
            title: asset ? "Unreal asset stage" : "Pipeline scope", ignoreFocusOut: true,
        });
        if (!stage) return;
        const { stageId, anchorSlot } = stage;
        const fixed = asset && anchorSlot ? { slot: anchorSlot, receipt: asset.asset } : undefined;
        const inputBindings = await this.pipelineInputs(target, entry.id, graph, stageId, fixed, request.inputBindings);
        if (!inputBindings) return;
        const reviewed = Object.entries(inputBindings).map(([slot, receipt]) => `${slot} · ${receipt.receiptId} · ${receipt.identity}`);
        const grant = await reviewGrant(target.workspace, stageId ? "pipeline.stage" : "pipeline.run", target.graphFingerprint,
            "Run this pipeline selection?", [`${entry.id} · ${stage.label}`, graph.revision, ...reviewed].join("\n"));
        if (!grant) return;
        let result: PipelineRun | undefined;
        const observed = new Map<string, ArtefactRef>();
        const diagnostics: Diagnostic[] = [];
        try {
            result = await this.requests.run<PipelineRun>("sarga/pipelines/run", {
                ...selection, stageId, graphRevision: request.graphRevision ?? (graph.inputRevision ? graph.revision : undefined), inputBindings, grant,
            }, "Running Sarga pipeline", update => {
                for (const ref of update.outputs) observed.set(ref.receiptId ?? ref.uri, ref);
                diagnostics.push(...update.diagnostics);
                result = update.snapshot ?? result;
            });
        } finally {
            const evidence = {
                ...result,
                states: result?.states ?? {},
                diagnostics: result?.diagnostics.length ? result.diagnostics : diagnostics,
                evidence: [...observed.values(), ...(result?.evidence ?? [])],
            };
            if (Object.keys(evidence.states).length || evidence.evidence.length || evidence.diagnostics.length) {
                await this.showPipelineEvidence(request.pipeline, evidence);
            }
        }
    }

    private async showPipelineEvidence(pipeline: ArtefactRef, result: PipelineRun): Promise<void> {
        const receipts = Object.values(result.stageReceipts ?? {}).flat();
        const outputs = [...new Map([...result.evidence, ...receipts].map(ref => [ref.receiptId ?? ref.uri, ref])).values()];
        const lineage = result.receiptLineage ?? [];
        const links = lineage.map(item => [
            `${item.stageId} · ${item.outputId} · ${item.receipt.receiptId}`,
            ...item.dependencyReceiptIds.map(id => `  Input receipt · ${id}`),
        ].join("\n"));
        const attributed = new Set(lineage.map(item => item.receipt.receiptId));
        if (outputs.some(ref => ref.receiptId && !attributed.has(ref.receiptId))) {
            links.push("Some retained outputs have no reported pipeline stage lineage.");
        }
        await this.views.open("Sarga pipeline evidence", summary(pipeline, result.states, result.diagnostics,
            links.join("\n"), outputs), lineage.length > 0);
        if (!lineage.length) return;
        const selected = await vscode.window.showQuickPick(lineage.map(item => ({
            label: `${item.stageId} · ${item.outputId}`,
            detail: `${item.receipt.receiptId} · ${item.receipt.identity}`,
            ref: item.receipt,
        })), { title: "Open pipeline stage receipt", ignoreFocusOut: true });
        if (!selected) return;
        const view = await this.requests.read<ArtefactView>("sarga/artefacts/open", selected.ref);
        await this.views.open(selected.label, summary(view.ref, view.metadata, view.diagnostics, view.representation, view.entries));
    }

    private async pipelineInputs(
        target: TargetRef, pipeline: string, graph: PipelineGraph, stageId?: string,
        fixed?: { readonly slot: string; readonly receipt: ArtefactRef },
        pinned: Readonly<Record<string, ArtefactRef>> = {},
    ): Promise<Record<string, ArtefactRef> | undefined> {
        const ports = graph.nodes.find(node => node.id === stageId)?.sdkStage?.inputs ?? [];
        const required = ports.filter(port => port.producer?.kind === "stage");
        if (!required.length) return pinned;
        const inventory = await readSavedArtefacts(this.requests, target);
        const selected: [string, ArtefactRef][] = [];
        for (const port of required) {
            const matching = inventory.filter(({ ref, metadata }) =>
                metadata.availability === "current" && metadata.pipelineRef === pipeline &&
                metadata.workflowGraphRevision === graph.revision && metadata.stageId === port.producer?.identity &&
                metadata.workflowOutputId === port.producer?.outputId && ref.receiptId &&
                ref.format === port.type && metadata.formatVersion === String(port.version));
            if (!matching.length) {
                throw new Error(`Run ${port.producer?.identity} to save a matching receipt for ${port.id}.`);
            }
            const existing = fixed?.slot === port.id ? fixed.receipt : pinned[port.id];
            if (existing) {
                const exact = matching.find(({ ref }) => ref.receiptId === existing.receiptId && ref.identity === existing.identity);
                if (!exact) {
                    if (fixed?.slot === port.id) throw new Error("The selected asset receipt changed. Review the current asset.");
                    throw new Error(`The saved input for ${port.id} changed. Review the current pipeline.`);
                }
                selected.push([port.id, exact.ref]);
                continue;
            }
            const input = await vscode.window.showQuickPick(matching.map(({ ref }) => option(ref)),
                { title: `Saved input for ${port.id}` });
            if (!input) return undefined;
            selected.push([port.id, input.ref]);
        }
        return { ...pinned, ...Object.fromEntries(selected) };
    }

    private async asset(location: unknown, convert: boolean): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const locations = !convert && location instanceof vscode.Uri && location.scheme === "file" ? [location.toString()] : [];
        await this.browseAssets(target, convert, locations);
    }

    private async browseAssets(target: TargetRef, convert: boolean, locations: string[] = []): Promise<void> {
        const text = await vscode.window.showInputBox({ title: "Search Sarga assets", placeHolder: "Asset name" });
        if (text === undefined) return;
        const items = await this.assetPages(target, text, locations);
        const choice = await vscode.window.showQuickPick(items.map(item => ({
            label: item.metadata.name ?? item.asset.format,
            description: item.metadata.availability,
            detail: item.asset.uri,
            item,
        })), { title: "Sarga asset" });
        if (!choice) return;
        const view = await this.requests.read<AssetView>("sarga/assets/inspect", choice.item.asset);
        await this.presentAsset("Sarga asset", view, !convert);
        if (!convert) return;
        if (linkedUnrealAssetPipeline(view)) {
            await this.openPipeline(target, true, view);
            return;
        }
        const choices = (view.recipes ?? []).filter(recipe => !recipe.prerequisites.length);
        if (!choices.length) {
            const issues = (view.recipes ?? []).flatMap(recipe => recipe.prerequisites).concat(view.diagnostics);
            throw new Error(issues.map(issue => issue.message).join("\n") || "The SDK has no eligible recipe for this saved asset.");
        }
        const selected = await vscode.window.showQuickPick(choices.map(recipe => ({
            label: recipe.id, description: recipe.action, detail: `${recipe.profile} · ${recipe.destination}`, recipe,
        })), { title: "SDK asset recipe", ignoreFocusOut: true });
        if (selected) await this.applyAssetRecipe(target, view.asset, selected.recipe);
    }

    private async viewAsset(ref: ArtefactRef, title: string, preview: boolean): Promise<void> {
        await this.presentAsset(title, await this.requests.read<AssetView>("sarga/assets/inspect", ref), preview);
    }

    private async assetSource(ref: ArtefactRef): Promise<void> {
        const view = await this.requests.read<AssetView>("sarga/assets/inspect", ref);
        const source = view.asset.source;
        const paths = view.provenance?.sources ?? [];
        const uri = source?.uri ?? (paths.length === 1 ? paths[0] :
            paths.length ? await vscode.window.showQuickPick([...paths], { title: "Sarga asset source" }) : undefined);
        if (uri) await this.views.openSource(uri, source);
        else if (!paths.length) throw new Error("Sarga did not report a source for the selected asset.");
    }

    private async contextualAsset(candidate: ContextualActionCandidate | undefined, action: string): Promise<void> {
        const selected = candidate?.evidence?.assetRecipe;
        if (!selected || selected.action.toLowerCase() !== action) throw new Error("Select the exact SDK recipe for this asset.");
        const ref = savedResult(candidate);
        const view = await this.requests.read<AssetView>("sarga/assets/inspect", ref);
        const recipe = view.recipes?.find(current => isDeepStrictEqual(current, selected) && !current.prerequisites.length);
        if (!recipe || !isDeepStrictEqual(view.asset, ref)) {
            throw new Error("The asset receipt or recipe changed. Review the current SDK recipe.");
        }
        await this.applyAssetRecipe(selectedTarget(candidate), view.asset, recipe);
    }

    private async applyAssetRecipe(target: TargetRef, asset: ArtefactRef, recipe: AssetRecipe): Promise<void> {
        const settings = Object.entries(recipe.settings).map(([name, value]) => `${name} = ${value}`);
        const native = recipe.native ? [
            `Source asset · ${recipe.native.source.receiptId} · ${recipe.native.source.digest}`,
            `Unreal project · ${recipe.native.project.receiptId} · ${recipe.native.project.digest}`,
            ...(recipe.native.prior ? [`Prior asset · ${recipe.native.prior.receiptId} · ${recipe.native.prior.digest}`] : []),
            `Package · ${recipe.native.packagePath}`,
            `Settings schema · ${recipe.native.settingsSchema}`,
        ] : [];
        const grant = await reviewGrant(target.workspace, "asset.convert", target.graphFingerprint, "Apply this SDK asset recipe?",
            [asset.uri, asset.receiptId, asset.identity, `${recipe.id} · ${recipe.revision}`, recipe.profile, recipe.destination,
                ...native, ...recipe.inputs.map(port => `Input · ${port.id} · ${port.type} · ${port.shape}`),
                ...recipe.outputs.map(port => `Output · ${port.id} · ${port.type} · ${port.shape}`), ...settings].filter(Boolean).join("\n"));
        if (!grant) return;
        const result = await this.requests.run<AssetView>("sarga/assets/convert",
            { source: asset, target, recipe: recipe.id, reviewedRecipe: recipe, grant }, "Applying Sarga asset recipe");
        await this.presentAsset("Sarga converted asset", result);
    }

    private async assetPages(target: TargetRef, text: string, locations: string[]): Promise<AssetView[]> {
        const items: AssetView[] = [];
        const seen = new Set<string>();
        let revision: string | undefined;
        let cursor: string | undefined;
        do {
            const page: Page<AssetView> = await this.requests.read("sarga/assets/search", { target, text, locations, cursor });
            revision ??= page.revision;
            if (page.revision !== revision) throw new Error("The SDK asset inventory changed. Open the selection again.");
            items.push(...page.items);
            cursor = page.next;
            if (cursor && seen.has(cursor)) throw new Error("The SDK returned the same asset page twice.");
            if (cursor) seen.add(cursor);
        } while (cursor);
        return items;
    }

    private async presentAsset(title: string, view: AssetView, showPreview = true): Promise<void> {
        const provenance = view.provenance;
        const evidence = [
            ...view.dependencies.map(ref => `Dependency · ${ref.receiptId ?? ref.identity} · ${ref.uri}`),
            ...view.usedBy.map(ref => `Used by · ${ref.receiptId ?? ref.identity} · ${ref.uri}`),
            ...(provenance ? [
            ...provenance.sources.map(source => `Source · ${source}`),
            ...provenance.graphUsages.map(usage => `Workflow · ${usage}`),
            ...provenance.dependencies.map(link => `Input · ${link.receiptId} · ${link.availability} · ${link.digest ?? ""}`),
            ...provenance.derivedVariants.map(link => `Derived output · ${link.receiptId} · ${link.availability} · ${link.digest ?? ""}`),
            ...(!provenance.dependencyCatalogueAvailable ? ["Some dependency revisions are unavailable."] : []),
            ...(!provenance.derivedVariantsComplete ? ["The SDK returned a partial derived output inventory."] : []),
            ] : []),
        ].join("\n");
        const description = summary(view.asset, { ...view.metadata, ...view.settings }, view.diagnostics,
            evidence, [...view.dependencies, ...view.usedBy, ...view.variants, ...view.previews]);
        const preview = showPreview && view.previews.find(ref => vscode.Uri.parse(ref.uri).scheme === "file");
        if (preview) {
            const resource = vscode.Uri.parse(preview.uri);
            this.views.panel(title, webview => `<img alt="Saved asset preview" src="${escapeHtml(webview.asWebviewUri(resource).toString())}">
<pre>${escapeHtml(description)}</pre>`, resource);
        } else {
            await this.views.open(title, description, !showPreview);
        }
    }

    private async storyboard(location: unknown, run: boolean): Promise<void> {
        const resource = location instanceof vscode.Uri ? location : vscode.window.activeTextEditor?.document.uri;
        const root = await this.storyboardFolder(resource, location instanceof vscode.Uri);
        if (!root) return;
        if (!run && await this.hasStoryboardLibrary(root)) return this.presentation.openWorkspace(root);
        const standalone = await this.presentation.workspace(root.toString());
        if (standalone) {
            return this.presentation.browse(standalone.workspace, run, undefined, ref => this.openStoryboardNative(ref),
                () => this.projects.activeTarget(root));
        }
        const target = await this.projects.activeTarget(resource ?? root);
        if (!target) return;
        const boards: StoryboardView[] = [];
        const seen = new Set<string>();
        let cursor: string | undefined;
        let revision: string | undefined;
        do {
            const page: Page<StoryboardView> = await this.requests.read("sarga/storyboards/list", { target, cursor });
            revision ??= page.revision;
            if (page.revision !== revision) throw new Error("The storyboard catalogue changed. Open the selection again.");
            boards.push(...page.items);
            cursor = page.next;
            if (cursor && seen.has(cursor)) throw new Error("The SDK returned the same storyboard page twice.");
            if (cursor) seen.add(cursor);
        } while (cursor);
        const selected = await vscode.window.showQuickPick(boards.map(item => ({
            label: item.title, description: item.revision, item,
        })), { title: "Sarga storyboard" });
        if (!selected) return;
        const board = await this.requests.read<StoryboardView>("sarga/storyboards/open", selected.item.board);
        this.showStoryboard(board, undefined, true);
        if (run) {
            await this.produceStoryboard(target, board);
        } else {
            const choices = [
                ...board.shots.map(shot => ({ label: shot.title, description: shot.length, shot })),
                ...(board.outputs.length ? [{ label: "Whole-board outputs", description: board.revision, shot: undefined }] : []),
            ];
            const choice = await vscode.window.showQuickPick(choices,
                { title: "Preview a storyboard", placeHolder: "Escape keeps the board open", ignoreFocusOut: true });
            if (!choice) return;
            const shot = choice.shot;
            if (this.playback && (shot ? shot.savedPreviews?.length : board.savedPreviews?.length)) {
                await this.presentStoryboardPlayback(board, shot?.id, true);
                return;
            }
            if (!shot) {
                const source = board.outputs.length === 1 ? board.outputs[0] : await this.pick(board.outputs);
                if (source) this.play(board.title, await this.requests.read<MediaView>("sarga/media/preview",
                    { target: source.target ?? target, source }));
                return;
            }
            const media = shot.media.length > 1 ? await this.pick(shot.media) : shot.media[0];
            if (!media) return;
            const view = await this.requests.read<MediaView>("sarga/storyboards/shotPreview",
                { board: board.board, id: shot.id, media, time: shot.start ?? "PT0S" });
            this.play(shot.title, view);
        }
    }

    private async hasStoryboardLibrary(root: vscode.Uri): Promise<boolean> {
        try {
            const stat = await vscode.workspace.fs.stat(vscode.Uri.joinPath(root, "src/main/storyboards/library.yaml"));
            return !!(stat.type & vscode.FileType.File);
        } catch (failure) {
            const code = (failure as NodeJS.ErrnoException).code;
            if (["FileNotFound", "FileNotADirectory", "ENOENT", "ENOTDIR"].includes(code ?? "")) return false;
            throw failure;
        }
    }

    private async storyboardFolder(resource: vscode.Uri | undefined, explicit: boolean): Promise<vscode.Uri | undefined> {
        const folder = resource && vscode.workspace.getWorkspaceFolder(resource)?.uri;
        if (resource?.scheme === "file" && !resource.authority) {
            for (let candidate = explicit ? resource : vscode.Uri.joinPath(resource, "..");;) {
                if (await this.hasStoryboardLibrary(candidate)) return candidate;
                if (!folder || candidate.path === folder.path) break;
                const parent = vscode.Uri.joinPath(candidate, "..");
                if (parent.path === candidate.path || !candidate.path.startsWith(folder.path.replace(/\/$/u, "") + "/")) break;
                candidate = parent;
            }
        }
        if (folder) return folder;
        if (explicit && resource) return resource;
        const folders = vscode.workspace.workspaceFolders ?? [];
        if (folders.length === 1) return folders[0].uri;
        if (folders.length > 1) return (await vscode.window.showWorkspaceFolderPick({ placeHolder: "Select a storyboard workspace" }))?.uri;
        if (!resource) throw new Error("Open a workspace folder to view its storyboards.");
        return undefined;
    }

    private async storyboardSource(location: unknown, openActions?: OpenActions): Promise<void> {
        const uri = location instanceof vscode.Uri ? location : vscode.window.activeTextEditor?.document.uri;
        if (!uri || uri.scheme !== "file" || uri.authority) throw new Error("Select the saved local storyboard source.");
        if (vscode.workspace.textDocuments.some(document => document.uri.toString() === uri.toString() && document.isDirty)) {
            throw new Error("Save the storyboard source before opening its board.");
        }
        const root = await this.storyboardFolder(uri, false);
        const standalone = root && await this.presentation.workspace(root.toString());
        if (standalone) {
            if (/^library\.ya?ml$/iu.test(basename(uri.path)) &&
                uri.path === vscode.Uri.joinPath(root, "src/main/storyboards", basename(uri.path)).path) {
                return this.presentation.openWorkspace(root);
            }
            return this.presentation.browse(standalone.workspace, false, uri.toString(), ref => this.openStoryboardNative(ref),
                () => this.projects.activeTarget(uri));
        }
        const workspace = await this.projects.workspaceFor(uri);
        if (!workspace) throw new Error("Open the Sarga project that owns the storyboard source.");
        const bytes = await vscode.workspace.fs.readFile(uri);
        await this.storyboardGallery(workspace, undefined, {
            uri: uri.toString(), contentDigest: createHash("sha256").update(bytes).digest("hex"),
        }, openActions);
    }

    private async openStoryboardNative(ref: ArtefactRef): Promise<void> {
        const result = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
        await this.views.open("Sarga storyboard output", summary(result.ref, result.metadata, result.diagnostics));
    }

    private async storyboardGallery(workspace: WorkspaceRef | undefined, target: TargetRef | undefined,
        source: Pick<SourceSpan, "uri" | "contentDigest"> | undefined, openActions?: OpenActions): Promise<void> {
        const owner = target?.workspace ?? workspace;
        if (!owner) throw new Error("Select the Sarga project that owns the storyboard.");
        const boards: StoryboardView[] = [];
        const diagnostics = new Set<string>();
        const cursors = new Set<string>();
        let cursor: string | undefined;
        let revision: string | undefined;
        do {
            const page = await this.requests.read<StoryboardGalleryPage>("sarga/storyboards/project", {
                workspace: owner, ...(target && { target }), cursor,
            });
            revision ??= page.revision;
            if (page.revision !== revision || (page.next && cursors.has(page.next))) {
                throw new Error("The project storyboard catalogue changed. Open the selection again.");
            }
            if (page.next) cursors.add(page.next);
            cursor = page.next;
            boards.push(...page.items.filter(board => !source || ((board.sdkIdentity?.source ?? board.board.source?.uri) === source.uri &&
                (!source.contentDigest || !board.sdkIdentity?.sourceDigest || source.contentDigest === board.sdkIdentity.sourceDigest))));
            for (const { target: selected, diagnostics: reported } of page.targetDiagnostics) {
                for (const item of reported) diagnostics.add(`${selected.module} · ${selected.target} · ${item.message}`);
            }
        } while (cursor);

        if (source && boards.length === 1) {
            await this.openStoryboardEntry(boards[0].board, undefined, openActions);
            return;
        }
        const entries = boards.map(board => ({
            label: board.title,
            description: [board.board.target?.module, board.board.target?.target, board.sdkIdentity?.kind,
                board.sdkIdentity?.library ?? board.sdkIdentity?.sourceKind].filter(Boolean).join(" · "),
            detail: [board.revision, board.sdkIdentity?.source ?? board.board.uri].filter(Boolean).join(" · "),
            thumbnail: storyboardImage(board.thumbnail),
            board,
        }));
        this.views.panel("Sarga storyboards", webview => [
            `<p>${escapeHtml(owner.root)}</p>`,
            ...entries.map(item => `<article><h2>${escapeHtml(item.label)}</h2>
${storyboardThumbnail(webview, item.thumbnail, item.label)}<p>${escapeHtml(item.description)}</p>
${item.board.description ? `<p>${escapeHtml(item.board.description)}</p>` : ""}<p>${escapeHtml(item.detail)}</p></article>`),
            ...[...diagnostics].map(message => `<p>${escapeHtml(message)}</p>`),
            ...(!entries.length ? ["<p>Sarga reported no storyboards for this selection.</p>"] : []),
        ].join(""), entries.flatMap(item => item.thumbnail ? [item.thumbnail] : []), true);
        if (!entries.length) return;
        const chosen = (await vscode.window.showQuickPick(entries, { title: "Sarga project storyboards", ignoreFocusOut: true }))?.board;
        if (chosen) await this.openStoryboardEntry(chosen.board, undefined, openActions);
    }

    private async openStoryboardEntry(ref: ArtefactRef, shotId: string | undefined, openActions?: OpenActions): Promise<void> {
        const board = await this.requests.read<StoryboardView>("sarga/storyboards/open", ref);
        const shot = shotId ? board.shots.find(item => item.id === shotId) : undefined;
        if (shotId && !shot) throw new Error("The selected shot is no longer in this board revision.");
        this.showStoryboard(board, shotId, !!openActions);
        if (!openActions || shotId) return;
        const selection = await vscode.window.showQuickPick([
            { label: "Whole board", shotId: undefined },
            ...board.shots.map(item => ({ label: item.title, detail: item.id, shotId: item.id })),
        ], { title: "Storyboard actions", ignoreFocusOut: true });
        if (selection) await openActions({
            workspace: board.board.target?.workspace, subject: { evidence: { storyboard: { board: board.board, shotId: selection.shotId } } },
        });
    }

    private showStoryboard(board: StoryboardView, shotId?: string, preserveFocus = false): void {
        const { title, markup, images } = this.storyboardPresentation(board, shotId);
        this.views.panel(title, markup, images, preserveFocus);
    }

    private async openStoryboardPlayback(ref: ArtefactRef, shotId: string | undefined, choose: boolean): Promise<void> {
        const board = await this.requests.read<StoryboardView>("sarga/storyboards/open", ref);
        await this.presentStoryboardPlayback(board, shotId, choose);
    }

    private async presentStoryboardPlayback(board: StoryboardView, shotId: string | undefined, choose: boolean): Promise<void> {
        const shot = shotId ? board.shots.find(item => item.id === shotId) : undefined;
        if (shotId && !shot) throw new Error("The selected shot is no longer in this board revision.");
        const { title, markup, images } = this.storyboardPresentation(board, shotId);
        if (this.playback) await this.playback.open(board, shot, markup, images, choose);
        else this.views.panel(title, markup, images);
    }

    private storyboardPresentation(board: StoryboardView, shotId?: string) {
        const shots = shotId ? board.shots.filter(shot => shot.id === shotId) : board.shots;
        const cover = shotId ? undefined : storyboardImage(board.thumbnail);
        const thumbnails = new Map(shots.flatMap(shot => {
            const image = shot.media.map(storyboardImage).find(uri => uri !== undefined);
            return image ? [[shot.id, image] as const] : [];
        }));
        return {
            title: (shotId && shots[0]?.title) || board.title,
            markup: (webview: vscode.Webview) => storyboardMarkup(board, shotId, (id, title) =>
                storyboardThumbnail(webview, id ? thumbnails.get(id) : cover, title)),
            images: [...(cover ? [cover] : []), ...thumbnails.values()],
        };
    }

    private async produceStoryboard(target: TargetRef, board: StoryboardView): Promise<void> {
        const scope = await vscode.window.showQuickPick([
            { label: "Whole board", shotId: undefined },
            ...board.shots.map(shot => ({ label: shot.title, shotId: shot.id })),
        ], { title: "Storyboard production scope", ignoreFocusOut: true });
        if (!scope) return;
        const choices = await this.requests.read<readonly StoryboardAction[]>("sarga/storyboards/actions",
            { board: board.board, shotId: scope.shotId });
        const eligible = choices.filter(action => !action.prerequisites.length);
        if (!eligible.length) {
            throw new Error(choices.flatMap(action => action.prerequisites).map(issue => issue.message).join("\n") ||
                "The installed SDK has no production action for this storyboard selection.");
        }
        const picked = await vscode.window.showQuickPick(eligible.map(action => ({
            label: action.id, description: action.profile, detail: action.producingTarget, action,
        })), { title: "SDK storyboard action" });
        if (!picked) return;
        await this.runStoryboardProduction(target, board, scope.label, picked.action);
    }

    private async contextualStoryboardProduction(candidate: ContextualActionCandidate | undefined,
        open: (ref: ArtefactRef) => Promise<void>): Promise<void> {
        const selected = candidate?.evidence?.storyboardAction;
        if (!selected) throw new Error("Select the exact SDK storyboard action.");
        const board = await this.requests.read<StoryboardView>("sarga/storyboards/open", savedResult(candidate));
        const shotId = candidate?.evidence?.shotId;
        const shot = shotId ? board.shots.find(item => item.id === shotId) : undefined;
        if (board.revision !== selected.boardRevision || (shotId && !shot)) {
            throw new Error("The storyboard or selected shot changed. Review the current storyboard.");
        }
        const actions = await this.requests.read<readonly StoryboardAction[]>("sarga/storyboards/actions", { board: board.board, shotId });
        const current = actions.find(item => isDeepStrictEqual(item, selected) && item.prerequisites.length === 0);
        if (!current) throw new Error("The storyboard production action changed. Review the current actions.");
        await this.runStoryboardProduction(selectedTarget(candidate), board, shot?.title ?? "Whole board", current, open);
    }

    private async runStoryboardProduction(target: TargetRef, board: StoryboardView, scope: string, action: StoryboardAction,
        open?: (ref: ArtefactRef) => Promise<void>): Promise<void> {
        const details = [board.title, board.revision, scope, action.id, action.revision, action.profile, action.producingTarget];
        if (action.review?.sequenceId) details.push(`Sequence ${action.review.sequenceId}`);
        for (const id of action.review?.entryIds ?? []) details.push(`Entry · ${id}`);
        const grant = await reviewGrant(target.workspace, "storyboard.run", target.graphFingerprint,
            "Produce the selected storyboard output?", details.join("\n"));
        if (!grant) return;
        const evidence = new Map<string, ArtefactRef>();
        const diagnostics: Diagnostic[] = [];
        try {
            const outputs = await this.requests.run<readonly ArtefactRef[]>("sarga/storyboards/produce",
                { board: board.board, action, grant }, "Producing storyboard output",
                update => {
                    update.outputs.forEach(ref => evidence.set(ref.receiptId ?? ref.uri, ref));
                    diagnostics.push(...update.diagnostics);
                });
            outputs.forEach(ref => evidence.set(ref.receiptId ?? ref.uri, ref));
        } finally {
            if (evidence.size || diagnostics.length) {
                await this.views.open("Sarga storyboard output", summary(board.board, {
                    Board: board.title, Revision: board.revision, Scope: scope,
                    ...(action.shotId && { Shot: action.shotId }),
                    ...(action.review?.entryIds.length && { Entries: action.review.entryIds.join(", ") }),
                }, diagnostics, undefined, [...evidence.values()]));
            }
        }
        if (!open || !evidence.size) return;
        const output = (await vscode.window.showQuickPick([...evidence.values()].map(option),
            { title: "Open storyboard result" }))?.ref;
        if (output) await open(output);
    }

    private async media(location: unknown, render: boolean): Promise<void> {
        const target = await this.projects.activeTarget(location);
        const ref = target && await this.pickArtefact(target);
        if (!target || !ref) return;
        const base = { target, source: ref };
        return render ? this.renderMedia(base) : this.previewMedia(base);
    }

    private async previewMedia(selection: MediaRequest): Promise<void> {
        const view = await this.requests.read<MediaView>("sarga/media/preview", selection);
        if (!selection.savedFrame && frameBundles.has(selection.source.format)) {
            const savedFrame = await this.chooseSavedFrame(view);
            if (savedFrame) this.play("Sarga media", await this.requests.read<MediaView>("sarga/media/preview", { ...selection, savedFrame }));
        } else {
            this.play("Sarga media", view);
        }
    }

    private async renderMedia(base: MediaRequest): Promise<void> {
        const { target, source: ref } = base;
        const options = base.renderChoice ? [base.renderChoice] :
            await this.requests.read<MediaRenderChoice[]>("sarga/media/renderOptions", base);
        const available = options.filter(choice => choice.prerequisites.length === 0 && choice.ranges.length > 0);
        if (available.length === 0) throw new Error(options.flatMap(choice => choice.prerequisites)[0]?.message ??
            "The selected source has no declared render products.");
        const choice = base.renderChoice ?? (await vscode.window.showQuickPick(available.map(choice => ({
            label: choice.product ?? choice.pass, description: choice.profile, detail: choice.planes.join(", "), choice,
        })), { title: "Sarga render product and profile" }))?.choice;
        if (!choice) return;
        const intervals = choice.ranges.map(interval => `${interval.start}:${interval.endExclusive - 1}`);
        const range = await vscode.window.showInputBox({
            title: "Render frame range", prompt: `Choose an interval within ${intervals.join(", ")}`, value: intervals[0],
            validateInput: input => {
                const frames = frameRange(input);
                return frames && choice.ranges.some(row => row.start <= frames[0] && row.endExclusive > frames[1])
                    ? undefined : "Enter an ordered interval within the selected render product's ranges.";
            },
        });
        const frames = range && frameRange(range);
        if (!frames) return;
        const selection = { ...base, firstFrame: frames[0], lastFrame: frames[1], renderChoice: choice };
        const reviews = await this.requests.read<MediaRenderChoice[]>("sarga/media/renderOptions", selection);
        const reviewed = reviews.find(row => row.id === choice.id && row.revision === choice.revision);
        if (!reviewed?.review) throw new Error("Sarga did not return a review for the selected interval.");
        const grant = await reviewGrant(target.workspace, "media.render", target.graphFingerprint, "Render the selected range?",
            `${ref.identity} · ${range} · ${reviewed.product ?? reviewed.pass} · ${reviewed.profile}`);
        if (!grant) return;
        const request: MediaRequest = {
            ...selection, variant: reviewed.pass, profile: reviewed.profile, renderChoice: reviewed, grant,
        };
        let evidence: RenderResult | undefined;
        const outputs = new Map<string, ArtefactRef>();
        const diagnostics: Diagnostic[] = [];
        const remember = (items: readonly ArtefactRef[]) =>
            items.forEach(item => outputs.set(item.receiptId ?? item.uri, item));
        try {
            evidence = await this.requests.run<RenderResult>("sarga/media/render", request, "Rendering Sarga media", update => {
                remember(update.outputs);
                diagnostics.push(...update.diagnostics);
                if (update.snapshot) evidence = update.snapshot;
            });
        } finally {
            if (evidence) remember(evidence.outputs);
            if (evidence || outputs.size || diagnostics.length) {
                const frames = evidence?.frameOutcomes.map(frame =>
                    [`${frame.range.start}–${frame.range.endExclusive - 1}`, frame.state, frame.receipt?.receiptId].filter(Boolean).join(" · ")).join(", ");
                await this.views.open("Sarga render evidence", summary(ref, {
                    ...(frames && { "Frame outcomes": frames }),
                    ...(evidence?.missingFrames.length && { "Missing frames": evidence.missingFrames.join(", ") }),
                }, evidence?.diagnostics.length ? evidence.diagnostics : diagnostics, undefined, [...outputs.values()]));
            }
        }
    }

    private play(title: string, view: MediaView): void {
        const resource = view.resource ? vscode.Uri.parse(view.resource) : undefined;
        this.views.panel(title, webview => {
            const uri = resource?.scheme === "file" ? escapeHtml(webview.asWebviewUri(resource).toString()) : undefined;
            const visual = !uri ? "" : view.kind === "image" ? `<img src="${uri}" alt="${escapeHtml(title)}">` :
                view.kind === "video" ? `<video controls src="${uri}"></video>` :
                view.kind === "audio" ? `<audio controls src="${uri}"></audio>` : "";
            const properties = { ...view.metadata, ...view.settings, ...(view.duration ? { Duration: view.duration } : {}) };
            const facts = Object.entries(properties).map(([name, value]) =>
                `<dt>${escapeHtml(name)}</dt><dd>${escapeHtml(value)}</dd>`).join("");
            const outputs = view.variants.map(item =>
                `<li>${escapeHtml(item.format)} · ${escapeHtml(item.receiptId ?? item.uri)}</li>`).join("");
            return `${visual}<p>${escapeHtml(view.source.uri)}</p><dl>${facts}</dl>${outputs ? `<ul>${outputs}</ul>` : ""}${issues(view.diagnostics)}`;
        }, resource);
    }

    private async openNative(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        const ref = target && await this.pickArtefact(target);
        if (!target || !ref) return;
        const kind = await vscode.window.showQuickPick(["Asset", "Media"], { title: "Native Sarga tool" });
        if (!kind) return;
        if (kind === "Media") return this.openNativeMedia(target, ref);
        return this.openNativeAsset(target, ref);
    }

    private async openNativeAsset(target: TargetRef, ref: ArtefactRef): Promise<void> {
        const grant = await reviewGrant(target.workspace, "asset.open-native", target.graphFingerprint,
            "Open this output in its configured native tool?", ref.uri);
        if (!grant) return;
        const destination = await this.requests.read<string>("sarga/creative/openNative", { selection: ref, grant });
        await vscode.env.openExternal(vscode.Uri.parse(destination));
    }

    private async openNativeMedia(target: TargetRef, source: ArtefactRef, frame?: SavedMediaFrame,
        expected?: MediaHandoffPlan["tools"][number]): Promise<void> {
        if (!frame && frameBundles.has(source.format)) {
            frame = await this.chooseSavedFrame(await this.requests.read<MediaView>("sarga/media/preview", { target, source }));
            if (!frame) return;
        }
        const plan = await this.requests.read<MediaHandoffPlan>("sarga/media/handoffPlan", { source, frame });
        const [tool] = plan.tools;
        if (!tool || plan.tools.length !== 1 || !plan.review || plan.prerequisites.length > 0) {
            throw new Error(plan.prerequisites[0]?.message ?? "Sarga has no qualified native application for this selection.");
        }
        if (expected && (tool.id !== expected.id || tool.profile !== expected.profile || tool.revision !== expected.revision)) {
            throw new Error("The qualified native application changed. Open Sarga Actions again.");
        }
        const frameDetail = frame ? ` · ${frame.product ?? frame.pass} frame ordinal ${frame.ordinal}` : "";
        const grant = await reviewGrant(target.workspace, "media.open-native", target.graphFingerprint,
            `Open ${plan.format} in ${tool.id} (${tool.profile})?`, `${source.uri}${frameDetail}`);
        if (!grant) return;
        const snapshot = await this.requests.read<string>("sarga/media/handoffOpen", { plan, grant });
        await this.views.open("Sarga native media", `${tool.id}\n${snapshot}`);
    }

    private async chooseSavedFrame(view: MediaView): Promise<SavedMediaFrame | undefined> {
        const pass = view.metadata.pass || (await vscode.window.showInputBox({
            title: "Saved render product", prompt: "Enter the declared product ID.",
        }))?.trim();
        if (!pass) return undefined;
        const profile = view.profile;
        if (!profile) throw new Error("Sarga did not report the saved render profile.");
        const input = await vscode.window.showInputBox({
            title: "Saved frame", prompt: `Enter the frame ordinal within ${pass}.`, value: "0",
            validateInput: value => /^\d+$/.test(value.trim()) && Number.isSafeInteger(Number(value))
                ? undefined : "Enter a nonnegative frame ordinal.",
        });
        return input === undefined ? undefined : { pass, profile, ordinal: Number(input), product: view.settings.productId ?? pass };
    }

    private async artefacts(target: TargetRef): Promise<ArtefactRef[]> {
        return (await readSavedArtefacts(this.requests, target))
            .filter(view => !view.metadata.availability || view.metadata.availability === "current")
            .map(view => view.ref);
    }

    private async pickArtefact(target: TargetRef): Promise<ArtefactRef | undefined> {
        return this.pick(await this.artefacts(target));
    }

    private async pick(refs: readonly ArtefactRef[]): Promise<ArtefactRef | undefined> {
        return (await vscode.window.showQuickPick(refs.map(option), { title: "Exact Sarga output" }))?.ref;
    }
}

function option(ref: ArtefactRef) {
    return { label: ref.format, description: ref.uri, detail: ref.identity, ref };
}

function artefactName(ref: ArtefactRef): string {
    return vscode.Uri.parse(ref.uri).path.replace(/\/$/u, "").split("/").pop() || ref.format;
}

function savedResult(candidate?: ContextualActionCandidate): ArtefactRef {
    const ref = candidate?.evidence?.ref;
    if (!ref) throw new Error("Select the exact saved Sarga result.");
    return ref;
}

function selectedTarget(candidate?: ContextualActionCandidate): TargetRef {
    if (!candidate?.target) throw new Error("Select the owning Sarga target for this action.");
    return candidate.target;
}

function savedMedia(candidate?: ContextualActionCandidate): MediaRequest {
    const media = candidate?.evidence?.media;
    if (!media) throw new Error("Select an SDK-supported media action for this receipt.");
    return media;
}

function pipelineDefinition(candidate?: ContextualActionCandidate): PipelineDefinitionQuery {
    const source = candidate?.workflow?.pipelineSource;
    const workspace = candidate?.workflow?.pipelineWorkspace;
    if (!source || !workspace) throw new Error("Select the exact saved pipeline definition.");
    return { source, workspace };
}

async function existingPipelineOutput(uri: vscode.Uri): Promise<string | undefined> {
    try {
        const stat = await vscode.workspace.fs.stat(uri);
        if (stat.type !== vscode.FileType.File) throw new Error("Choose a local file for the converted pipeline.");
        return `${stat.ctime}:${stat.mtime}:${stat.size}`;
    } catch (failure) {
        if (failure instanceof vscode.FileSystemError && failure.code === "FileNotFound") return undefined;
        throw failure;
    }
}

function summary(ref: ArtefactRef, fields: Readonly<Record<string, string>>, diagnostics: readonly Diagnostic[],
    content?: string, outputs: readonly ArtefactRef[] = []): string {
    const issues = diagnostics.flatMap(item => [
        `${item.code}: ${item.message}`,
        ...(item.sourceLocation ? [`At ${[item.sourceLocation.file, item.sourceLocation.line, item.sourceLocation.column]
            .filter(part => part != null).join(":")}`] : []),
        ...(item.logReferences ?? []).map(log => `Native log · ${log}`),
    ]);
    return [ref.uri, `${ref.format} · ${ref.identity}`, ...Object.entries(fields).map(([name, value]) => `${name}: ${value}`),
        ...issues, ...outputs.map(item => `${item.format} · ${item.uri} · ${item.identity}`),
        content ?? ""].join("\n");
}

const frameBundles = new Set(["unreal.storyboard.media", "sarga.rendering.frame-sequence-files", "sarga.blender.rendered-frame-files"]);

function frameRange(input: string): readonly [number, number] | undefined {
    const match = input.trim().match(/^(-?\d+)\s*:\s*(-?\d+)$/);
    if (!match) return undefined;
    const start = Number(match[1]);
    const end = Number(match[2]);
    return Number.isSafeInteger(start) && Number.isSafeInteger(end) && start <= end ? [start, end] : undefined;
}

function pipelineMarkup(graph: PipelineGraph, stageId?: string): string {
    const nodes = new Map(graph.nodes.map((node, index) => [node.id, { node, index }]));
    const label = (id: string, slot?: string) => {
        const item = nodes.get(id);
        const name = escapeHtml(item?.node.label ?? id);
        const title = slot ? `${name} · ${escapeHtml(slot)}` : name;
        return item ? `<a href="#stage-${item.index}">${title}</a>` : title;
    };
    const slots = (fields: Readonly<Record<string, string>>) => Object.entries(fields)
        .map(([name, value]) => `${escapeHtml(name)} · ${escapeHtml(value)}`).join(", ");
    const typed = (ports: readonly PipelineSlot[]) => ports.map(port =>
        escapeHtml([port.id, port.version === undefined ? port.type : `${port.type}@${port.version}`, port.shape,
            port.producer && `${port.producer.kind} ${port.producer.identity}${port.producer.outputId ? `.${port.producer.outputId}` : ""}`,
        ].filter(Boolean).join(" · "))).join(", ");
    const stages = graph.nodes.map((node, index) => {
        const parameters = slots(node.parameterTypes ?? {});
        const native = node.sdkStage;
        const action = native ? [`${native.operation}@${native.operationVersion}`, native.executor, native.tool, native.profile,
            native.location && [native.location.file, native.location.line, native.location.column].filter(part => part != null).join(":"),
        ].filter(Boolean).join(" · ") : node.destination ?? "";
        return `<article id="stage-${index}">${node.id === stageId ? "<p>Selected stage</p>" : ""}<h3>${escapeHtml(node.label)}</h3><p>${escapeHtml(action)}</p>
<p>Inputs ${native ? typed(native.inputs) : slots(node.inputTypes)}</p>${parameters ? `<p>Parameters ${parameters}</p>` : ""}
<p>Outputs ${native ? typed(native.outputs) : slots(node.outputTypes)}</p></article>`;
    }).join("");
    const connections = Object.entries(graph.dependencies).flatMap(([consumer, producers]) =>
        producers.map(producer => `<li>${label(producer)} <span aria-label="precedes">→</span> ${label(consumer)}</li>`),
    ).join("");
    const conns = connections ? `<h2>Stage dependencies</h2><ul class="connections">${connections}</ul>` : "";
    const handoffs = graph.handoffs.map(edge => `<tr><td>${label(edge.fromNode, edge.fromSlot)}</td>
<td>${label(edge.toNode, edge.toSlot)}</td><td>${escapeHtml(edge.contract ?? "")}</td></tr>`).join("");
    const exports = graph.exports?.map(output =>
        `<li>${escapeHtml(output.id)} · ${label(output.producer.identity, output.producer.outputId)}
            ${output.destination ? ` → ${escapeHtml(output.destination)}` : ""}</li>`).join("");
    return `<p>${graph.resolved ? "Resolved graph" : "Authored graph"} · ${escapeHtml(graph.revision)}</p>
<nav aria-label="Pipeline stages"><ol>${graph.nodes.map((node, index) =>
        `<li><a href="#stage-${index}">${escapeHtml(node.label)}</a></li>`).join("")}</ol></nav>
${conns}<h2>Stages</h2>${stages}<h2>Typed handoffs</h2><table><thead><tr><th>Producer</th><th>Consumer</th><th>Contract</th></tr></thead>
<tbody>${handoffs}</tbody></table>${exports ? `<h2>Pipeline outputs</h2><ul>${exports}</ul>` : ""}
${issues(graph.diagnostics)}`;
}

function storyboardImage(ref?: ArtefactRef): vscode.Uri | undefined {
    if (!ref || !/^(?:image\/)?(?:png|jpe?g|webp)$/iu.test(ref.format)) return undefined;
    const uri = vscode.Uri.parse(ref.uri);
    return uri.scheme === "file" && !uri.authority ? uri : undefined;
}

function storyboardThumbnail(webview: vscode.Webview, uri: vscode.Uri | undefined, title: string): string {
    if (!uri) return "";
    return `<img class="storyboard-thumbnail" loading="lazy" src="${escapeHtml(webview.asWebviewUri(uri).toString())}" alt="${escapeHtml(title)}">`;
}

function storyboardMarkup(view: StoryboardView, selectedShot: string | undefined,
    thumbnail: (shotId: string | undefined, title: string) => string): string {
    const identity = view.sdkIdentity;
    const clock = view.timing?.clock;
    const context = [view.board.target?.workspace.id, view.board.target?.module, view.board.target?.target,
        identity?.id, identity?.kind, identity?.subject, identity?.library, identity?.source ?? view.board.uri, view.revision,
        clock && `${clock.ticksPerSecond} ticks per second · origin ${clock.originTick}`].filter(Boolean).join(" · ");
    const groups = new Map((view.groups ?? []).map(group => [group.id, group]));
    const memberships = (id: string) => [...groups.values()].filter(group => group.entries.includes(id))
        .map(group => [group.parent ? groups.get(group.parent)?.title : undefined, group.title].filter(Boolean).join(" / "));
    const visible = view.shots.filter(shot => selectedShot === undefined || shot.id === selectedShot);
    const indices = new Map(visible.map((shot, index) => [shot.id, index]));
    const shots = visible.map((shot, index) => {
        const range = shot.resolvedRange;
        const timing = [shot.start && `Start ${shot.start}`, shot.length && `Hold ${shot.length}`,
            range && `Ticks ${range.start} to ${range.endExclusive} (exclusive)`]
            .filter((value): value is string => value !== undefined);
        const positions = (shot.resolvedCues ?? []).map(cue => `${cue.cueId} · ${cue.trackId} · tick ${cue.tick}`);
        const previews = (shot.savedPreviews ?? []).map(item =>
            [item.entryId, item.content.receiptId ?? item.content.uri, item.profileId].join(" · "));
        const facts = [[shot.position, shot.id, shot.panelId].filter(value => value !== undefined).join(" · "), ...memberships(shot.id), ...timing,
            ...positions, ...shot.annotations, ...Object.entries(shot.notes ?? {}).map(([kind, note]) => `${kind} · ${note}`),
            ...(shot.dialogueLinkIds ?? []).map(id => `Dialogue · ${id}`), ...shot.cues, ...(shot.cueTiming ?? []), ...previews];
        const media = shot.media.map(ref => `${ref.format} · ${ref.receiptId ?? vscode.Uri.parse(ref.uri).path}`);
        return `<li><article id="shot-${index}"><h2>${escapeHtml(shot.title)}</h2>${thumbnail(shot.id, shot.title)}
${[...facts, ...media].map(fact => `<p>${escapeHtml(fact)}</p>`).join("")}</article></li>`;
    }).join("");
    const shotTitles = new Map(view.shots.map(shot => [shot.id, shot.title]));
    const groupsMarkup = [...groups.values()].filter(group => !selectedShot || group.entries.includes(selectedShot)).map(group => `<article><h2>${escapeHtml(group.title)}</h2>
<p>${escapeHtml([group.id, group.parent].filter(Boolean).join(" · "))}</p>${group.description ? `<p>${escapeHtml(group.description)}</p>` : ""}
<ol>${group.entries.map(entry => {
        const title = escapeHtml(shotTitles.get(entry) ?? entry);
        const index = indices.get(entry);
        return `<li>${index === undefined ? title : `<a href="#shot-${index}">${title}</a>`} · ${escapeHtml(entry)}</li>`;
    }).join("")}</ol>
</article>`).join("");
    const navigation = visible.length > 1 ? `<nav aria-label="Storyboard entries"><ol>${visible.map((shot, index) =>
        `<li><a href="#shot-${index}">${escapeHtml(shot.title)}</a></li>`).join("")}</ol></nav>` : "";
    return `<p>${escapeHtml(context)}</p>${view.description ? `<p>${escapeHtml(view.description)}</p>` : ""}
${thumbnail(undefined, view.title)}${navigation}${groupsMarkup}<ol>${shots}</ol>${issues(view.diagnostics)}`;
}

function issues(diagnostics: readonly Diagnostic[]): string {
    return diagnostics.length ? `<ul>${diagnostics.map(item => `<li>${escapeHtml(item.message)}</li>`).join("")}</ul>` : "";
}
