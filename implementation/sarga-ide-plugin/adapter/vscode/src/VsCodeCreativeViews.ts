import * as vscode from "vscode";
import { readSavedArtefacts } from "./SavedArtefacts";
import {
    ArtefactView, AssetView, DeliveryChannel, DeliveryPlan, DeliveryReceipt, MediaRenderOption, MediaRequest, MediaView, NativeMediaPlan, SavedMediaFrame, SavedMediaSelection,
    PipelineEntry, PipelineGraph, PipelineRun, PipelineSlot, RenderResult, StoryboardAction, StoryboardView,
} from "./CreativeProtocol";
import { escapeHtml, ReadOnlyViews } from "./ReadOnlyViews";
import { ArtefactRef, Diagnostic, Page, TargetRef } from "./SargaProtocol";
import { reviewGrant, SargaRequests } from "./SargaRequests";
import { VsCodeProjectActions } from "./VsCodeProjectActions";

export class VsCodeCreativeViews {
    constructor(
        private readonly projects: VsCodeProjectActions,
        private readonly requests: SargaRequests,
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
            this.requests.command("sarga.reviewDelivery", location => this.delivery(location)),
        ];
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
        const view = await this.requests.read<ArtefactView>("sarga/artefacts/open", selected.ref);
        const heading = view.metadata.nativeKind ?? (view.reconstructed ? "Sarga reconstructed view" : "Sarga saved artefact");
        const provenance = [
            ...view.sources.map(source => `Source · ${source}`),
            ...view.dependencyReceiptIds.map(receipt => `Input receipt · ${receipt}`),
        ];
        await this.views.open(heading, summary(view.ref, view.metadata, view.diagnostics,
            [...provenance, view.representation ?? ""].join("\n"), view.entries));
    }

    private async pipeline(location: unknown, run: boolean): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const discover = await reviewGrant(target.workspace, "pipeline.discover", target.graphFingerprint,
            "Read the SDK pipeline catalogue?", target.target);
        if (!discover) return;
        const page = await this.requests.read<Page<PipelineEntry>>("sarga/pipelines/discover", { target, grant: discover });
        const chosen = await vscode.window.showQuickPick(page.items.filter(item => item.ref).map(entry => ({
            label: entry.name, description: entry.id, detail: entry.revision, entry,
        })), { title: "Sarga pipeline" });
        const entry = chosen?.entry;
        if (!entry?.ref) return;
        const inspect = await reviewGrant(target.workspace, "pipeline.inspect", target.graphFingerprint,
            "Open the selected pipeline graph?", `${entry.id}\n${entry.ref.identity}`);
        if (!inspect) return;
        const selection = { target, pipeline: entry.ref, registration: entry, inputs: [], grant: inspect };
        const graph = await this.requests.read<PipelineGraph>("sarga/pipelines/graph", selection);
        this.views.panel(entry.name, () => pipelineMarkup(graph));
        if (!run) return;
        if (!entry.runnable) throw new Error("The selected SDK registration has no runnable pipeline.");
        const stage = await vscode.window.showQuickPick([
            { label: "Whole pipeline" },
            ...(graph.inputRevision ? graph.nodes.map(node => ({ label: node.label, stageId: node.id })) : []),
        ], { title: "Pipeline scope" });
        if (!stage) return;
        const stageId = "stageId" in stage ? stage.stageId : undefined;
        const inputBindings = await this.pipelineInputs(target, entry.id, graph, stageId);
        if (!inputBindings) return;
        const reviewed = Object.entries(inputBindings).map(([slot, receipt]) => `${slot} · ${receipt.receiptId} · ${receipt.identity}`);
        const grant = await reviewGrant(target.workspace, stageId ? "pipeline.stage" : "pipeline.run", target.graphFingerprint,
            "Run this pipeline selection?", [`${entry.id} · ${stage.label}`, graph.revision, ...reviewed].join("\n"));
        if (!grant) return;
        let result: PipelineRun | undefined;
        try {
            result = await this.requests.run<PipelineRun>("sarga/pipelines/run", {
                ...selection, stageId, graphRevision: graph.inputRevision ? graph.revision : undefined, inputBindings, grant,
            }, "Running Sarga pipeline", update => { result = update.snapshot ?? result; });
        } finally {
            if (result && (Object.keys(result.states).length || result.evidence.length || result.diagnostics.length)) {
                const receipts = Object.values(result.stageReceipts ?? {}).flat();
                await this.views.open("Sarga pipeline evidence", summary(entry.ref, result.states, result.diagnostics,
                    undefined, [...new Map([...result.evidence, ...receipts].map(ref => [ref.receiptId ?? ref.uri, ref])).values()]));
            }
        }
    }

    private async pipelineInputs(
        target: TargetRef, pipeline: string, graph: PipelineGraph, stageId?: string,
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
        await this.presentAsset("Sarga asset", view);
        if (!convert) return;
        const choices = (view.recipes ?? []).filter(recipe => !recipe.prerequisites.length);
        if (!choices.length) {
            const issues = (view.recipes ?? []).flatMap(recipe => recipe.prerequisites).concat(view.diagnostics);
            throw new Error(issues.map(issue => issue.message).join("\n") || "The SDK has no eligible recipe for this saved asset.");
        }
        const selected = await vscode.window.showQuickPick(choices.map(recipe => ({
            label: recipe.id, description: recipe.action, detail: `${recipe.profile} · ${recipe.destination}`, recipe,
        })), { title: "SDK asset recipe" });
        if (!selected) return;
        const recipe = selected.recipe;
        const settings = Object.entries(recipe.settings).map(([name, value]) => `${name} = ${value}`);
        const grant = await reviewGrant(target.workspace, "asset.convert", target.graphFingerprint, "Apply this SDK asset recipe?",
            [view.asset.identity, `${recipe.id} · ${recipe.revision}`, recipe.profile, recipe.destination, ...settings].join("\n"));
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

    private async presentAsset(title: string, view: AssetView): Promise<void> {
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
        const preview = view.previews.find(ref => vscode.Uri.parse(ref.uri).scheme === "file");
        if (preview) {
            const resource = vscode.Uri.parse(preview.uri);
            this.views.panel(title, webview => `<img alt="Saved asset preview" src="${escapeHtml(webview.asWebviewUri(resource).toString())}">
<pre>${escapeHtml(description)}</pre>`, resource);
        } else {
            await this.views.open(title, description);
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
        this.views.panel(board.title, () => storyboardMarkup(board));
        if (run) {
            await this.produceStoryboard(target, board);
        } else {
            const shot = (await vscode.window.showQuickPick(board.shots.map(item => ({
                label: item.title, description: item.length, item,
            })), { title: "Preview a storyboard shot", placeHolder: "Escape keeps the board open" }))?.item;
            if (!shot) return;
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
        ], { title: "Storyboard production scope" });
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
        const grant = await reviewGrant(target.workspace, "storyboard.run", target.graphFingerprint,
            "Produce the selected storyboard output?",
            [board.title, board.revision, scope.label, action.id, action.revision, action.profile, action.producingTarget].join("\n"));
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
        if (!render) {
            const view = await this.requests.read<MediaView>("sarga/media/preview", { target, source: ref });
            this.play("Sarga media", view);
            return;
        }
        const options: MediaRenderOption[] = [];
        const seen = new Set<string>();
        let cursor: string | undefined;
        do {
            const page: Page<MediaRenderOption> = await this.requests.read("sarga/media/renderOptions",
                { target, source: ref, cursor, limit: 50 });
            options.push(...page.items);
            cursor = page.next;
            if (cursor && seen.has(cursor)) throw new Error("Sarga repeated a render-option cursor.");
            if (cursor) seen.add(cursor);
        } while (cursor);
        const eligible = options.filter(option => option.prerequisites.length === 0);
        if (!eligible.length) throw new Error(options.flatMap(option => option.prerequisites)[0]?.message ??
            "The reviewed source has no eligible render option.");
        const choice = await vscode.window.showQuickPick(eligible.map(option => ({
            label: option.productId ?? option.passId, description: option.profileId,
            detail: option.planes.join(", "), option,
        })), { title: "Render product and profile" });
        if (!choice) return;
        const option = choice.option;
        const valid = (frames: readonly [number, number]) => option.allowedRanges.some(interval =>
            interval.start <= frames[0] && interval.endExclusive > frames[1]);
        const range = await vscode.window.showInputBox({
            title: "Render frame range", prompt: "Enter the first and last frame, for example 10:20",
            validateInput: input => {
                const frames = frameRange(input);
                return frames && valid(frames) ? undefined : "Choose an ordered range inside the declared product interval.";
            },
        });
        const frames = range && frameRange(range);
        if (!frames) return;
        const plan = await this.requests.read<Page<MediaRenderOption>>("sarga/media/renderOptions", {
            target, source: ref, limit: 50, selection: {
                optionId: option.optionId, optionRevision: option.optionRevision,
                ranges: [{ unit: "frames", start: frames[0], endExclusive: frames[1] + 1 }],
            },
        });
        const reviewed = plan.items[0];
        if (plan.items.length !== 1 || !reviewed?.reviewPlan) throw new Error("Sarga returned no exact render review.");
        const grant = await reviewGrant(target.workspace, "media.render", target.graphFingerprint, "Render the selected range?",
            `${ref.identity} · ${range} · ${reviewed.passId} · ${reviewed.profileId}`);
        if (!grant) return;
        const request: MediaRequest = {
            target, source: ref, variant: reviewed.passId, firstFrame: frames[0], lastFrame: frames[1],
            profile: reviewed.profileId, renderOption: reviewed, grant,
        };
        let evidence: RenderResult | undefined;
        try {
            evidence = await this.requests.run<RenderResult>("sarga/media/render", request, "Rendering Sarga media", update => {
                if (update.snapshot) evidence = update.snapshot;
            });
        } finally {
            if (evidence) {
                const frames = evidence.frameOutcomes.map(frame =>
                    `${frame.range.start}–${frame.range.endExclusive - 1} · ${frame.state}`).join(", ");
                await this.views.open("Sarga render evidence", summary(ref,
                    { "Frame outcomes": frames || evidence.missingFrames.join(", ") }, evidence.diagnostics, undefined, evidence.outputs));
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
        if (kind === "Media") {
            await this.openReviewedMedia(target, ref);
            return;
        }
        const grant = await reviewGrant(target.workspace, "asset.open-native", target.graphFingerprint,
            "Open this output in its configured native tool?", ref.uri);
        if (!grant) return;
        const destination = await this.requests.read<string>("sarga/creative/openNative", { selection: ref, grant });
        await vscode.env.openExternal(vscode.Uri.parse(destination));
    }

    private async openReviewedMedia(target: TargetRef, ref: ArtefactRef): Promise<void> {
        let selection: SavedMediaSelection = { source: ref };
        let details = ref.uri;
        if (ref.format === "sarga.blender.rendered-frame-files" || ref.format === "sarga.rendering.frame-sequence-files") {
            const row = await this.requests.read<ArtefactView>("sarga/artefacts/open", ref);
            const passId = row.metadata.mediaPassId || await vscode.window.showInputBox({ prompt: "Saved pass ID" });
            const profileId = row.metadata.profileId || await vscode.window.showInputBox({ prompt: "Saved profile ID" });
            const ordinal = await vscode.window.showInputBox({
                prompt: "Saved frame ordinal, starting at zero",
                validateInput: value => /^\d+$/.test(value) && Number.isSafeInteger(Number(value)) ? undefined : "Enter a nonnegative integer.",
            });
            if (!passId || !profileId || ordinal === undefined) return;
            const productId = ref.format === "sarga.rendering.frame-sequence-files"
                ? await vscode.window.showInputBox({ prompt: "Product ID (blank if the saved pass has one product)" }) : "";
            if (productId === undefined) return;
            selection = { source: ref, frame: { passId, profileId, ordinal: Number(ordinal), ...(productId ? { productId } : {}) } };
            const frame = await this.requests.read<SavedMediaFrame>("sarga/media/savedFrame", selection);
            details = `${ref.uri} · frame ${frame.sourceFrame} · ${frame.productId} · ${frame.digest}`;
        }
        const plan = await this.requests.read<NativeMediaPlan>("sarga/media/planOpen", { selection });
        if (!plan.reviewPlan) {
            await this.views.open("Native media", plan.prerequisites.map(item => item.message).join("\n"));
            return;
        }
        const tool = plan.tools[0];
        const grant = await reviewGrant(target.workspace, "media.open-native", target.graphFingerprint,
            `Open the reviewed ${plan.format} in ${tool.profileId}?`, details);
        if (grant) await this.requests.read<string>("sarga/media/openReviewed", { plan, grant });
    }

    private async delivery(location: unknown): Promise<void> {
        const target = await this.projects.activeTarget(location);
        if (!target) return;
        const channels = await this.requests.read<readonly DeliveryChannel[]>("sarga/delivery/channels", target);
        const channel = (await vscode.window.showQuickPick(channels.map(item => ({
            label: item.label,
            description: item.destination ?? item.kind,
            detail: [...item.formats, ...item.prerequisites.map(diagnostic => diagnostic.message)].join(" · "),
            item,
        })), { title: "Distribution channel" }))?.item;
        if (!channel) return;
        if (channel.prerequisites.length) {
            await this.views.open(channel.label, channel.prerequisites.map(diagnostic => diagnostic.message).join("\n"));
            return;
        }
        const action = channel.actions.length > 1
            ? await vscode.window.showQuickPick([...channel.actions], { title: "Delivery action" })
            : channel.actions[0];
        if (channel.actions.length && !action) return;
        const refs = (await this.artefacts(target, channel.variantId)).filter(ref =>
            (!channel.formats.length || channel.formats.includes(ref.format)) &&
            (!channel.actions.length || !!ref.receiptId));
        const picked = await vscode.window.showQuickPick(refs.map(option), { title: "Exact delivery outputs", canPickMany: true });
        if (!picked?.length) return;
        const plan = await this.requests.read<DeliveryPlan>("sarga/delivery/prepare",
            { target, channelId: channel.id, outputs: picked.map(item => item.ref), actionId: action });
        const detail = [
            plan.channel.destination ?? plan.channel.label,
            plan.native && `Action · ${plan.native.actionId} · Build variant · ${plan.native.variantId}`,
            ...plan.request.outputs.map((ref, index) => {
                const artifact = plan.native?.packages[index];
                return [artifact?.artifactName, ref.format, ref.uri, ref.identity, ref.receiptId].filter(Boolean).join(" · ");
            }),
        ].filter(Boolean).join("\n");
        await this.views.open("Sarga delivery review", [detail, ...plan.diagnostics.map(item => item.message)].join("\n"));
        if (!plan.channel.capabilities.available.includes("submit") || plan.diagnostics.some(item => item.severity === "error")) return;
        const grant = await reviewGrant(target.workspace, "delivery.submit", plan.approvalFingerprint, "Submit the reviewed outputs?", detail);
        if (!grant) return;
        const receipt = await this.requests.run<DeliveryReceipt>("sarga/delivery/submit", { selection: plan, grant }, "Submitting reviewed outputs");
        const evidence = [receipt.receipt, ...receipt.evidence].flatMap(ref => ref ? [ref.uri] : []);
        await this.views.open("Sarga delivery receipt", [
            receipt.status, receipt.native?.destination, receipt.native?.id, receipt.native?.providerReceiptId,
            ...evidence, ...receipt.diagnostics.map(item => item.message),
        ].filter(Boolean).join("\n"));
    }

    private async artefacts(target: TargetRef, variantId?: string): Promise<ArtefactRef[]> {
        return (await readSavedArtefacts(this.requests, target))
            .filter(view => !view.metadata.availability || view.metadata.availability === "current")
            .filter(view => !variantId || view.metadata.variantId === variantId)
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

function summary(ref: ArtefactRef, fields: Readonly<Record<string, string>>, diagnostics: readonly Diagnostic[],
    content?: string, outputs: readonly ArtefactRef[] = []): string {
    return [ref.uri, `${ref.format} · ${ref.identity}`, ...Object.entries(fields).map(([name, value]) => `${name}: ${value}`),
        ...diagnostics.map(item => `${item.code}: ${item.message}`), ...outputs.map(item => `${item.format} · ${item.uri} · ${item.identity}`),
        content ?? ""].join("\n");
}

function frameRange(input: string): readonly [number, number] | undefined {
    const match = input.match(/^(-?\d+):(-?\d+)$/);
    if (!match) return undefined;
    const start = Number(match[1]);
    const end = Number(match[2]);
    return Number.isSafeInteger(start) && Number.isSafeInteger(end + 1) && start <= end ? [start, end] : undefined;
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
    const context = [identity?.kind, identity?.subject, identity?.source, view.revision].filter(Boolean).join(" · ");
    const groups = new Map((view.groups ?? []).map(group => [group.id, group]));
    const memberships = (id: string) => [...groups.values()].filter(group => group.entries.includes(id))
        .map(group => [group.parent ? groups.get(group.parent)?.title : undefined, group.title].filter(Boolean).join(" / "));
    const shots = view.shots.map(shot => {
        const timing = [shot.start && `Start ${shot.start}`, shot.length && `Hold ${shot.length}`]
            .filter((value): value is string => value !== undefined);
        const facts = [...memberships(shot.id), ...timing, ...shot.annotations, ...shot.cues, ...(shot.cueTiming ?? [])];
        const media = shot.media.map(ref => `${ref.format} · ${ref.receiptId ?? vscode.Uri.parse(ref.uri).path}`);
        return `<li><article><h2>${escapeHtml(shot.title)}</h2>
${[...facts, ...media].map(fact => `<p>${escapeHtml(fact)}</p>`).join("")}</article></li>`;
    }).join("");
    return `<p>${escapeHtml(context)}</p><ol>${shots}</ol>${issues(view.diagnostics)}`;
}

function issues(diagnostics: readonly Diagnostic[]): string {
    return diagnostics.length ? `<ul>${diagnostics.map(item => `<li>${escapeHtml(item.message)}</li>`).join("")}</ul>` : "";
}
