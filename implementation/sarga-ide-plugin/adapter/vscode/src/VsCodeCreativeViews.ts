import * as vscode from "vscode";
import type { ContextualActionCandidate, PipelineSelection } from "./ActionContextProtocol";
import { linkedUnrealAssetPipeline, nativeAssetStages } from "./AssetPipeline";
import { readProjectArtefacts, readSavedArtefacts, readScopedArtefacts } from "./SavedArtefacts";
import type { ArtefactQuery } from "./SavedArtefacts";
import {
    ArtefactView, AssetView, MediaHandoffPlan, MediaRenderChoice, MediaRequest, MediaView, SavedMediaFrame,
    PipelineEntry, PipelineGraph, PipelineRun, PipelineSlot, RenderResult, StoryboardAction, StoryboardView,
} from "./CreativeProtocol";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import { ArtefactRef, ArtefactSummary, ComparisonView, Diagnostic, Page, TargetRef, WorkspaceRef } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import type { ContextualActionHandler } from "./VsCodeContextualActions";
import { VsCodeProjectActions } from "./VsCodeProjectActions";

export class VsCodeCreativeViews {
    constructor(
        private readonly projects: Pick<VsCodeProjectActions, "activeTarget">,
        private readonly requests: Pick<SargaRequests, "command" | "read" | "run">,
        private readonly views: ReadOnlyViews,
    ) {}

    bind(): vscode.Disposable[] {
        return [
            this.requests.command("sarga.inspectArtefact", location => this.inspect(location)),
            this.requests.command("sarga.viewPipeline", location => this.pipeline(location, false)),
            this.requests.command("sarga.runPipeline", location => this.pipeline(location, true)),
            this.requests.command("sarga.inspectAsset", location => this.asset(location, false)),
            this.requests.command("sarga.convertAsset", location => this.asset(location, true)),
            this.requests.command("sarga.openStoryboard", location => this.storyboard(location, false)),
            this.requests.command("sarga.runStoryboard", location => this.storyboard(location, true)),
            this.requests.command("sarga.previewMedia", location => this.media(location, false)),
            this.requests.command("sarga.renderMedia", location => this.media(location, true)),
            this.requests.command("sarga.openNative", location => this.openNative(location)),
        ];
    }

    contextualHandlers(open: (ref: ArtefactRef) => Promise<void>): [string, ContextualActionHandler][] {
        return [
            ["results.project", ({ scope, candidate }) => this.openResults(scope.workspace, candidate?.target, open)],
            ["results.source", ({ candidate }) => {
                const source = candidate?.workflow?.sourceReceipts;
                return source ? this.scopedResults("Results from this source", source, open)
                    : this.producingSource(savedResult(candidate));
            }],
            ["pipeline.results", ({ candidate }) => this.pipelineResults(candidate?.workflow?.pipeline, open)],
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

    private async openPipeline(target: TargetRef, run: boolean, asset?: AssetView): Promise<void> {
        const linkedPipeline = asset?.metadata.pipelineRef;
        const discover = await reviewGrant(target.workspace, "pipeline.discover", target.graphFingerprint,
            "Read the SDK pipeline catalogue?", target.target);
        if (!discover) return;
        const page = await this.requests.read<Page<PipelineEntry>>("sarga/pipelines/discover", { target, term: linkedPipeline, grant: discover });
        const entry = linkedPipeline ? page.items.find(item => item.id === linkedPipeline) :
            (await vscode.window.showQuickPick(page.items.filter(item => item.ref).map(entry => ({
                label: entry.name, description: entry.id, detail: entry.revision, entry,
            })), { title: "Sarga pipeline" }))?.entry;
        if (asset && !entry?.ref) throw new Error("The current SDK cannot find the asset’s declared pipeline.");
        if (!entry?.ref) return;
        const inspect = await reviewGrant(target.workspace, "pipeline.inspect", target.graphFingerprint,
            "Open the selected pipeline graph?", `${entry.id}\n${entry.ref.identity}`);
        if (!inspect) return;
        const selection = { target, pipeline: entry.ref, registration: entry, inputs: [], grant: inspect };
        const graph = await this.requests.read<PipelineGraph>("sarga/pipelines/graph", selection);
        this.views.panel(entry.name, () => pipelineMarkup(graph), undefined, run);
        if (!run) return;
        if (!entry.runnable) throw new Error("The selected SDK registration has no runnable pipeline.");
        const candidates: { label: string; stageId?: string; anchorSlot?: string }[] =
            asset ? nativeAssetStages(asset, graph) : [
                { label: "Whole pipeline" },
                ...(graph.inputRevision ? graph.nodes.map(node => ({ label: node.label, stageId: node.id })) : []),
            ];
        if (asset && !candidates.length) throw new Error("The selected receipt has no current Unreal import or reimport stage.");
        const stage = await vscode.window.showQuickPick(candidates, {
            title: asset ? "Unreal asset stage" : "Pipeline scope", ignoreFocusOut: true,
        });
        if (!stage) return;
        const { stageId, anchorSlot } = stage;
        const fixed = asset && anchorSlot ? { slot: anchorSlot, receipt: asset.asset } : undefined;
        const inputBindings = await this.pipelineInputs(target, entry.id, graph, stageId, fixed);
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
                ...selection, stageId, graphRevision: graph.inputRevision ? graph.revision : undefined, inputBindings, grant,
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
                await this.showPipelineEvidence(entry.ref, evidence);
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
    ): Promise<Record<string, ArtefactRef> | undefined> {
        const ports = graph.nodes.find(node => node.id === stageId)?.sdkStage?.inputs ?? [];
        const required = ports.filter(port => port.producer?.kind === "stage");
        if (!required.length) return {};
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
            if (fixed?.slot === port.id) {
                const exact = matching.find(({ ref }) => ref.receiptId === fixed.receipt.receiptId &&
                    ref.identity === fixed.receipt.identity);
                if (!exact) throw new Error("The selected asset receipt changed. Review the current asset.");
                selected.push([port.id, exact.ref]);
                continue;
            }
            const input = await vscode.window.showQuickPick(matching.map(({ ref }) => option(ref)),
                { title: `Saved input for ${port.id}` });
            if (!input) return undefined;
            selected.push([port.id, input.ref]);
        }
        return Object.fromEntries(selected);
    }

    private async asset(location: unknown, convert: boolean): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const locations = !convert && location instanceof vscode.Uri && location.scheme === "file" ? [location.toString()] : [];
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
        if (!selected) return;
        const recipe = selected.recipe;
        const settings = Object.entries(recipe.settings).map(([name, value]) => `${name} = ${value}`);
        const native = recipe.native ? [
            `Source asset · ${recipe.native.source.receiptId} · ${recipe.native.source.digest}`,
            `Unreal project · ${recipe.native.project.receiptId} · ${recipe.native.project.digest}`,
            ...(recipe.native.prior ? [`Prior asset · ${recipe.native.prior.receiptId} · ${recipe.native.prior.digest}`] : []),
            `Package · ${recipe.native.packagePath}`,
        ] : [];
        const grant = await reviewGrant(target.workspace, "asset.convert", target.graphFingerprint, "Apply this SDK asset recipe?",
            [view.asset.identity, `${recipe.id} · ${recipe.revision}`, recipe.profile, recipe.destination, ...native, ...settings].join("\n"));
        if (!grant) return;
        const result = await this.requests.run<AssetView>("sarga/assets/convert",
            { source: view.asset, target, recipe: recipe.id, reviewedRecipe: recipe, grant }, "Applying Sarga asset recipe");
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
        const evidence = provenance ? [
            ...provenance.sources.map(source => `Source · ${source}`),
            ...provenance.graphUsages.map(usage => `Workflow · ${usage}`),
            ...provenance.dependencies.map(link => `Input · ${link.receiptId} · ${link.availability} · ${link.digest ?? ""}`),
            ...provenance.derivedVariants.map(link => `Derived output · ${link.receiptId} · ${link.availability} · ${link.digest ?? ""}`),
            ...(!provenance.dependencyCatalogueAvailable ? ["Some dependency revisions are unavailable."] : []),
            ...(!provenance.derivedVariantsComplete ? ["The SDK returned a partial derived output inventory."] : []),
        ].join("\n") : undefined;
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
        const target = await this.projects.activeTarget(location);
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
        this.views.panel(board.title, () => storyboardMarkup(board), undefined, true);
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
        const action = picked.action;
        const details = [board.title, board.revision, scope.label, action.id, action.revision, action.profile, action.producingTarget];
        if (action.review?.sequenceId) details.push(`Sequence ${action.review.sequenceId}`);
        const grant = await reviewGrant(target.workspace, "storyboard.run", target.graphFingerprint,
            "Produce the selected storyboard output?", details.join("\n"));
        if (!grant) return;
        const evidence = new Map<string, ArtefactRef>();
        try {
            const outputs = await this.requests.run<readonly ArtefactRef[]>("sarga/storyboards/produce",
                { board: board.board, action, grant }, "Producing storyboard output",
                update => update.outputs.forEach(ref => evidence.set(ref.receiptId ?? ref.uri, ref)));
            outputs.forEach(ref => evidence.set(ref.receiptId ?? ref.uri, ref));
        } finally {
            if (evidence.size) {
                await this.views.open("Sarga storyboard output", summary(board.board, {}, [], undefined, [...evidence.values()]));
            }
        }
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
        const grant = await reviewGrant(target.workspace, `${kind.toLowerCase()}.open-native`, target.graphFingerprint,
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

function savedMedia(candidate?: ContextualActionCandidate): MediaRequest {
    const media = candidate?.evidence?.media;
    if (!media) throw new Error("Select an SDK-supported media action for this receipt.");
    return media;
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

function pipelineMarkup(graph: PipelineGraph): string {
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
        return `<article id="stage-${index}"><h3>${escapeHtml(node.label)}</h3><p>${escapeHtml(action)}</p>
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

function storyboardMarkup(view: StoryboardView): string {
    const identity = view.sdkIdentity;
    const clock = view.timing?.clock;
    const context = [identity?.kind, identity?.subject, identity?.source, view.revision,
        clock && `${clock.ticksPerSecond} ticks per second · origin ${clock.originTick}`].filter(Boolean).join(" · ");
    const groups = new Map((view.groups ?? []).map(group => [group.id, group]));
    const memberships = (id: string) => [...groups.values()].filter(group => group.entries.includes(id))
        .map(group => [group.parent ? groups.get(group.parent)?.title : undefined, group.title].filter(Boolean).join(" / "));
    const shots = view.shots.map(shot => {
        const range = shot.resolvedRange;
        const timing = [shot.start && `Start ${shot.start}`, shot.length && `Hold ${shot.length}`,
            range && `Ticks ${range.start} to ${range.endExclusive} (exclusive)`]
            .filter((value): value is string => value !== undefined);
        const positions = (shot.resolvedCues ?? []).map(cue => `${cue.cueId} · ${cue.trackId} · tick ${cue.tick}`);
        const facts = [...memberships(shot.id), ...timing, ...positions, ...shot.annotations, ...shot.cues, ...(shot.cueTiming ?? [])];
        const media = shot.media.map(ref => `${ref.format} · ${ref.receiptId ?? vscode.Uri.parse(ref.uri).path}`);
        return `<li><article><h2>${escapeHtml(shot.title)}</h2>
${[...facts, ...media].map(fact => `<p>${escapeHtml(fact)}</p>`).join("")}</article></li>`;
    }).join("");
    return `<p>${escapeHtml(context)}</p><ol>${shots}</ol>${issues(view.diagnostics)}`;
}

function issues(diagnostics: readonly Diagnostic[]): string {
    return diagnostics.length ? `<ul>${diagnostics.map(item => `<li>${escapeHtml(item.message)}</li>`).join("")}</ul>` : "";
}
