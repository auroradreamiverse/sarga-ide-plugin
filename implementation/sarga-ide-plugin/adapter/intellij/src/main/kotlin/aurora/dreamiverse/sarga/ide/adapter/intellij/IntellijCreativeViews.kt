package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSlot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourcePipelineUse
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

@Service(Service.Level.PROJECT)
internal class IntellijCreativeViews(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()
    private val projects get() = project.service<IntellijProjectActions>()
    private val views get() = project.service<IntellijEvidenceViews>()
    private val scoped get() = project.service<IntellijScopedResults>()

    suspend fun contextual(action: IntellijCreativeAction, choice: IntellijActionCandidate) {
        choice.diagnostic?.let { error(it.description()) }
        when (action) {
            IntellijCreativeAction.PIPELINE_INSPECT,
            IntellijCreativeAction.PIPELINE_VALIDATE,
            IntellijCreativeAction.PIPELINE_CONVERT,
            -> {
                val selection = checkNotNull(choice.workflow) { "Select a saved pipeline definition." }
                val query = IntellijPipelineSourceQuery(
                    checkNotNull(selection.pipelineWorkspace),
                    checkNotNull(selection.pipelineSource),
                )
                val definitions = IntellijPipelineDefinitions(requests, views)
                when (action) {
                    IntellijCreativeAction.PIPELINE_INSPECT -> definitions.inspect(query)
                    IntellijCreativeAction.PIPELINE_VALIDATE -> definitions.validate(query)
                    else -> definitions.convert(query, checkNotNull(selection.pipelineFormat))
                }
            }

            IntellijCreativeAction.PIPELINE_VIEW,
            IntellijCreativeAction.PIPELINE_RUN,
            IntellijCreativeAction.PIPELINE_STAGE,
            -> {
                val target = checkNotNull(choice.target) { "Select the Sarga pipeline target." }
                val selection = choice.workflow?.pipeline
                if (selection == null) {
                    check(action != IntellijCreativeAction.PIPELINE_STAGE) {
                        "Select a stage in the resolved pipeline graph."
                    }
                    openPipeline(target, action == IntellijCreativeAction.PIPELINE_RUN)
                } else {
                    check(selection.target == target) { "The pipeline belongs to a different target." }
                    openSelectedPipeline(selection, action)
                }
            }

            IntellijCreativeAction.PIPELINE_SOURCE_USES -> sourcePipelines(
                checkNotNull(choice.workflow?.sourcePipelines) { "Select the producing or consuming source." },
            )

            IntellijCreativeAction.ASSET_BROWSE -> browseAssets(
                checkNotNull(choice.target) { "Select the Sarga asset target." },
                convert = false,
            )

            else -> contextualAsset(action, choice)
        }
    }

    suspend fun results(file: VirtualFile?) {
        val project = projects.currentProject(file)
        this.project.service<IntellijScopedResults>().workspace(project.workspace, null)
    }

    suspend fun artefact(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val inventory = readSavedArtefacts(requests, target)
        val selected =
            requests.choose("Saved Artefact", inventory) { view ->
                listOfNotNull(
                    view.ref.uri.path
                        ?.trimEnd('/')
                        ?.substringAfterLast('/'),
                    view.ref.format,
                    view.metadata["availability"],
                    view.metadata["stageId"],
                    view.ref.receiptId,
                    view.metadata["pipelineRef"],
                ).joinToString(" · ")
            } ?: return
        val artefact = requests.query<ArtefactView>(selected.ref, SargaWorkflowServer::artefact)
        val defaultTitle = if (artefact.reconstructed) "Reconstructed Artefact" else "Saved Artefact"
        val title = artefact.metadata["nativeKind"] ?: defaultTitle
        val summary =
            IntellijEvidenceViews.describe(artefact.ref, artefact.metadata, artefact.diagnostics, artefact.entries)
        val provenance =
            artefact.sources.map { "Source · $it" } + artefact.dependencyReceiptIds.map { "Input receipt · $it" }
        views.show(title, (listOf(summary) + provenance + artefact.representation.orEmpty()).joinToString("\n"))
        if (artefact.ref.receiptId != null) {
            IntellijArtefactProjection(requests, views).open(artefact, inventory.map { it.ref })
        }
    }

    suspend fun pipeline(
        file: VirtualFile?,
        run: Boolean,
    ) {
        val target = projects.activeTarget(file) ?: return
        openPipeline(target, run)
    }

    private suspend fun openPipeline(target: TargetRef, run: Boolean, linkedPipeline: String? = null) {
        val selection = selectPipeline(target, linkedPipeline) ?: return
        val graph = requests.query<PipelineGraph>(selection, SargaWorkflowServer::pipelineGraph)
        presentPipeline(selection, graph)
        if (run) runPipeline(selection, graph, requests, views)
    }

    private suspend fun openSelectedPipeline(selection: PipelineRequest, action: IntellijCreativeAction) {
        val registration = checkNotNull(selection.registration) { "Select the registered Sarga pipeline." }
        check(registration.ref == selection.pipeline) { "The pipeline registration changed. Open it again." }
        check(action != IntellijCreativeAction.PIPELINE_STAGE || selection.stageId != null) {
            "Select a stage in the resolved pipeline graph."
        }
        val target = selection.target
        val approval =
            requests.review(target.workspace, "pipeline.inspect", target.graphFingerprint,
                "Open ${registration.name} at ${selection.pipeline.identity}?")
                ?: return
        val graph = requests.query<PipelineGraph>(selection.copy(grant = approval), SargaWorkflowServer::pipelineGraph)
        val revision = selection.graphRevision
        check(graph.pipeline == selection.pipeline && (revision == null || revision == graph.revision)) {
            "The selected pipeline graph changed. Open the current graph again."
        }
        check(selection.stageId == null || graph.nodes.any { it.id == selection.stageId }) {
            "The selected stage is no longer in the pipeline graph."
        }
        presentPipeline(selection, graph)
        if (action != IntellijCreativeAction.PIPELINE_VIEW) {
            runPipeline(selection, graph, requests, views, pinned = true)
        }
    }

    private suspend fun presentPipeline(selection: PipelineRequest, graph: PipelineGraph) {
        val registration = checkNotNull(selection.registration)
        val selected = graph.nodes.singleOrNull { it.id == selection.stageId }
        val text = pipelineSummary(graph, selected)
        val actions = linkedMapOf<String, suspend () -> Unit>()
        actions["View Pipeline Results"] = results@{
            val stages =
                listOf(IntellijAssetPipeline.StageChoice(null, "Whole pipeline")) +
                    graph.nodes.map { IntellijAssetPipeline.StageChoice(it.id, it.label) }
            val stage = if (selected == null) requests.choose("Results Scope", stages) { it.label } ?: return@results
                else IntellijAssetPipeline.StageChoice(selected.id, selected.label)
            pipelineResults(selection.copy(stageId = stage.stageId, graphRevision = graph.revision, grant = null))
        }
        if (graph.resolved && graph.nodes.isNotEmpty()) {
            actions["Stage Actions"] = actions@{
                val stage = selected ?: requests.choose("Pipeline Stage", graph.nodes) { it.label } ?: return@actions
                stageActions(selection, graph, stage)
            }
        }
        views.show(selected?.label ?: registration.name, text, actions)
    }

    private suspend fun stageActions(selection: PipelineRequest, graph: PipelineGraph, stage: PipelineNode) {
        val exact = selection.copy(stageId = stage.id, graphRevision = graph.revision, grant = null)
        val workflow = IntellijWorkflowSelection(pipeline = IntellijPipelineSelection(exact, graph))
        val subject = IntellijActionSubject(workflow = workflow)
        val context = requests.actionContext(IntellijActionSelection(subject, selection.target.workspace))
        val offered = context.actions.filter { it.id in pipelineStageActions }
        val actions = offered.flatMap { action ->
            action.candidates.map { choice -> action to choice }
        }
        val (action, candidate) = requests.choose("Actions for ${stage.label}", actions) { (action, choice) ->
            listOfNotNull(action.label, (action.diagnostic ?: choice.diagnostic)?.description()).joinToString(" · ")
        } ?: return
        (action.diagnostic ?: candidate.diagnostic)?.let { error(it.description()) }
        if (action.id == "pipeline.results") {
            pipelineResults(checkNotNull(candidate.workflow?.pipeline))
        } else {
            contextual(checkNotNull(IntellijCreativeAction.forId(action.id)), candidate)
        }
    }

    private suspend fun sourcePipelines(query: IntellijSourcePipelineQuery) {
        val uses = mutableListOf<SourcePipelineUse>()
        val diagnostics = linkedSetOf<Diagnostic>()
        val visited = mutableSetOf<String>()
        var cursor = query.cursor
        do {
            val page =
                requests.query<IntellijSourcePipelinePage>(query.copy(cursor = cursor), SargaWorkflowServer::sourcePipelines)
            uses += page.items
            diagnostics += page.diagnostics
            cursor = page.next
            check(cursor == null || visited.add(cursor)) { "Sarga repeated a source pipeline page." }
        } while (cursor != null)
        val options = uses.distinct()
        val notes = listOf(query.source.uri.toString()) + options.map(::pipelineUseLabel) +
            diagnostics.map(Diagnostic::description) + listOfNotNull(
                "Sarga reported no related pipelines for this source.".takeIf { options.isEmpty() },
            )
        views.show("Sarga Source Pipeline Uses", notes.joinToString("\n"))
        if (options.isEmpty()) return
        val selected = requests.choose("Pipelines for This Source", options, ::pipelineUseLabel) ?: return
        val receipt = selected.receipt
        if (receipt == null) {
            openPipeline(selected.target, run = false, linkedPipeline = selected.pipelineId)
        } else {
            val detail = IntellijArtefactProjection(requests, views).reopen(receipt)
            scoped.present("Results for ${selected.pipelineId}", listOf(detail))
        }
    }

    suspend fun pipelineResults(selection: PipelineRequest) {
        val registration = checkNotNull(selection.registration) { "Select the registered Sarga pipeline." }
        check(registration.ref == selection.pipeline) { "Select the registered pipeline definition again." }
        val stage = selection.stageId
        val graph = selection.graphRevision
        check(stage == null || !graph.isNullOrBlank()) { "Select the stage from its recorded pipeline graph." }
        val query = ArtefactQuery(selection.target, null, null, null, stageId = stage)
        val owned = readScopedArtefacts(requests, query).filter { view ->
            view.ref.target == selection.target && view.ref.receiptId != null &&
                view.metadata["pipelineRef"] == registration.id && (stage == null || view.metadata["stageId"] == stage)
        }
        val results = owned.filter { graph == null || it.metadata["workflowGraphRevision"] == graph }
        val notes = buildList {
            add("Pipeline · ${registration.name} · ${registration.id}")
            add(if (graph == null) "Showing recorded graph revisions." else "Selected graph · $graph")
            if (owned.any { it.metadata["workflowGraphRevision"].isNullOrBlank() }) {
                add("Some pipeline receipts do not report a graph revision.")
            }
            if (results.any { it.metadata["stageId"].isNullOrBlank() || it.metadata["workflowOutputId"].isNullOrBlank() }) {
                add("Some pipeline receipts do not report a producing stage or output ID.")
            }
            if (results.isEmpty()) add("Sarga returned no saved receipt lineage for this pipeline selection.")
        }
        scoped.present("Results for ${stage ?: registration.name}", results, notes)
    }

    private suspend fun selectPipeline(
        target: TargetRef,
        linkedPipeline: String? = null,
    ): PipelineRequest? {
        val discover =
            requests.review(
                target.workspace,
                "pipeline.discover",
                target.graphFingerprint,
                "Discover the SDK pipelines for ${target.target}?",
            ) ?: return null
        val entries =
            pages { cursor ->
                requests.query<Page<PipelineEntry>>(
                    PipelineQuery(target, linkedPipeline, cursor, discover),
                    SargaWorkflowServer::pipelines,
                )
            }.filter { it.ref != null }
        val entry =
            if (linkedPipeline == null) {
                requests.choose("Sarga Pipeline", entries) { "${it.name} · ${it.revision}" }
            } else {
                checkNotNull(entries.singleOrNull { it.id == linkedPipeline }) {
                    "The current SDK cannot find the asset’s declared pipeline."
                }
            }
        return entry?.let {
            val ref = checkNotNull(it.ref)
            requests
                .review(
                    target.workspace,
                    "pipeline.inspect",
                    target.graphFingerprint,
                    "Open ${it.name} at ${ref.identity}?",
                )?.let { grant -> PipelineRequest(target, ref, null, emptyList(), null, grant, it) }
        }
    }

    suspend fun asset(
        file: VirtualFile?,
        convert: Boolean,
    ) {
        val target = projects.activeTarget(file) ?: return
        browseAssets(target, convert)
    }

    private suspend fun browseAssets(target: TargetRef, convert: Boolean) {
        val term = requests.text("Search Sarga Assets", "Asset name or path") ?: return
        val assets =
            pages { cursor ->
                requests.query<Page<AssetView>>(
                    AssetQuery(target, term, null, null, cursor),
                    SargaWorkflowServer::assets,
                )
            }
        requests
            .choose("Sarga Asset", assets) {
                "${it.metadata["name"] ?: it.asset.format} · ${it.metadata["availability"].orEmpty()} · ${it.asset.uri}"
            }?.let { chosen ->
                val view = openAsset(chosen.asset)
                views.show("Sarga Asset", assetSummary(view))
                view.previews.firstOrNull { it.uri.scheme == "file" }?.let { views.open(it.uri) }
                if (convert) {
                    val pipeline = IntellijAssetPipeline.linkedUnrealAssetPipeline(view)
                    if (pipeline == null) {
                        applyAssetRecipe(view, target, requests, views)
                    } else {
                        selectPipeline(target, pipeline)?.let { selection ->
                            val graph = requests.query<PipelineGraph>(selection, SargaWorkflowServer::pipelineGraph)
                            runPipeline(selection, graph, requests, views, view)
                        }
                    }
                }
            }
    }

    private suspend fun openAsset(ref: ArtefactRef): AssetView =
        requests.query<AssetView>(ref, SargaWorkflowServer::asset).also {
            check(it.asset == ref) { "The asset receipt changed. Open the current asset again." }
        }

    private suspend fun contextualAsset(action: IntellijCreativeAction, choice: IntellijActionCandidate) {
        val evidence = checkNotNull(choice.evidence) { "Select an exact saved Sarga asset." }
        val view = openAsset(evidence.ref)
        when (action) {
            IntellijCreativeAction.ASSET_INSPECT -> views.show("Sarga Asset", assetSummary(view))
            IntellijCreativeAction.ASSET_DEPENDENCIES -> views.show("Sarga Asset Dependencies", assetSummary(view))
            IntellijCreativeAction.ASSET_SOURCE -> {
                val source = view.asset.source
                val origins = view.provenance?.sources.orEmpty()
                val uri = source?.uri ?: origins.singleOrNull()
                    ?: requests.choose("Sarga Asset Source", origins) { "$it" }
                if (uri != null) views.source(uri, source)
            }
            IntellijCreativeAction.ASSET_PREVIEW -> {
                val local = view.previews.filter { it.uri.scheme == "file" && it.uri.authority == null }
                views.show("Sarga Asset Preview", assetSummary(view))
                val preview = local.singleOrNull() ?: local.takeIf { it.isNotEmpty() }?.let {
                    chooseRef("Sarga Asset Previews", it)
                }
                preview?.let { views.open(it.uri) }
            }
            IntellijCreativeAction.ASSET_NATIVE -> {
                val target = checkNotNull(choice.target) { "Select the asset's Sarga target." }
                openNativeAsset(target, view.asset)
            }
            IntellijCreativeAction.ASSET_IMPORT,
            IntellijCreativeAction.ASSET_REIMPORT,
            IntellijCreativeAction.ASSET_CONVERT,
            -> {
                val target = checkNotNull(choice.target) { "Select the asset's Sarga target." }
                val recipe = IntellijAssetPipeline.reviewedRecipe(view, action.id, evidence.assetRecipe)
                applyAssetRecipe(view, target, requests, views, recipe)
            }
            else -> error("The selected Sarga action does not apply to a saved asset.")
        }
    }

    suspend fun storyboard(
        file: VirtualFile?,
        run: Boolean,
    ) {
        val target = projects.activeTarget(file) ?: return
        val boards =
            pages { cursor ->
                requests.query<Page<StoryboardView>>(BoardList(target, cursor), SargaWorkflowServer::storyboards)
            }
        val selection = requests.choose("Sarga Storyboard", boards) { "${it.title} · ${it.revision}" } ?: return
        val board = requests.query<StoryboardView>(selection.board, SargaWorkflowServer::storyboard)
        views.show(board.title, storyboardSummary(board))
        if (run) {
            produceStoryboard(board, target, requests, views)
        } else {
            val choices =
                board.shots.map { it to it.title } +
                    if (board.outputs.isEmpty()) emptyList() else listOf(null to "Whole-board outputs")
            requests.choose("Preview Storyboard", choices) { it.second }?.let { (shot, _) ->
                if (shot == null) {
                    val source = board.outputs.singleOrNull() ?: chooseRef("Storyboard Outputs", board.outputs)
                    source?.let {
                        val request = MediaRequest(it.target ?: target, it, null, null, null, null, null)
                        views.media(board.title, requests.query<MediaView>(request, SargaWorkflowServer::preview))
                    }
                } else {
                    val selectedMedia = shot.media.singleOrNull() ?: chooseRef("Shot Media", shot.media)
                    selectedMedia?.let { ref ->
                        val preview = ShotPreview(board.board, shot.id, shot.start ?: Duration.ZERO, ref)
                        views.media(shot.title, requests.query<MediaView>(preview, SargaWorkflowServer::shotPreview))
                    }
                }
            }
        }
    }

    suspend fun media(
        file: VirtualFile?,
        render: Boolean,
    ) {
        val target = projects.activeTarget(file) ?: return
        val ref = chooseRef("Sarga Media Source", artefacts(target)) ?: return
        val base = MediaRequest(target, ref, null, null, null, null, null)
        val media = IntellijMediaViews(requests, views)
        if (render) media.render(base) else media.preview(base)
    }

    suspend fun openNative(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val ref = chooseRef("Sarga Native Tool Output", artefacts(target)) ?: return
        val kind = requests.choose("Sarga Native Tool", listOf("Asset", "Media")) { it } ?: return
        if (kind == "Media") {
            IntellijMediaViews(requests, views).openNative(MediaRequest(target, ref, null, null, null, null, null))
        } else {
            openNativeAsset(target, ref)
        }
    }

    private suspend fun openNativeAsset(target: TargetRef, ref: ArtefactRef) {
        val grant =
            requests.review(
                target.workspace,
                "asset.open-native",
                target.graphFingerprint,
                "Open ${ref.uri} in its configured native tool?\n${ref.receiptId.orEmpty()} · ${ref.identity}",
            ) ?: return
        val returned = requests.query<URI>(Confirmed(ref, grant), SargaWorkflowServer::openNative)
        withContext(Dispatchers.EDT) { BrowserUtil.browse(returned) }
    }

    private suspend fun artefacts(target: TargetRef): List<ArtefactRef> =
        readSavedArtefacts(requests, target).filter(ArtefactView::isAvailable).map { it.ref }

    private suspend fun chooseRef(
        title: String,
        refs: List<ArtefactRef>,
    ): ArtefactRef? = requests.choose(title, refs) { "${it.format} · ${it.identity} · ${it.uri}" }

    private suspend fun <T> pages(query: suspend (String?) -> Page<T>): List<T> =
        buildList {
            val first = query(null)
            addAll(first.items)
            val visited = mutableSetOf<String>()
            var next = first.next
            while (next != null) {
                check(visited.add(next)) { "The Sarga provider repeated a catalogue cursor." }
                val page = query(next)
                check(page.revision == first.revision) { "The Sarga catalogue changed. Open the selection again." }
                addAll(page.items)
                next = page.next
            }
        }
}

private val pipelineStageActions = setOf("pipeline.view", "pipeline.run-stage", "pipeline.results")

private data class IntellijSourcePipelinePage(
    val items: List<SourcePipelineUse>,
    val next: String?,
    val diagnostics: List<Diagnostic>,
)

private fun pipelineUseLabel(use: SourcePipelineUse): String =
    listOfNotNull(use.pipelineId, use.relation.name.lowercase(), use.stageId, use.graphRevision).joinToString(" · ")

private suspend fun runPipeline(
    selection: PipelineRequest,
    graph: PipelineGraph,
    requests: IntellijRequests,
    views: IntellijEvidenceViews,
    asset: AssetView? = null,
    pinned: Boolean = false,
) {
    val entry = checkNotNull(selection.registration)
    check(entry.runnable) { "The selected SDK registration has no runnable pipeline." }
    val stages =
        if (asset == null) {
            listOf(IntellijAssetPipeline.StageChoice(null, "Whole pipeline")) +
                graph.nodes.filter { it.sdkStage != null }.map { IntellijAssetPipeline.StageChoice(it.id, it.label) }
        } else {
            IntellijAssetPipeline.nativeAssetStages(asset, graph).also {
                check(it.isNotEmpty()) { "The selected receipt has no current Unreal import or reimport stage." }
            }
        }
    val title = if (asset == null) "Pipeline Execution Scope" else "Unreal Asset Stage"
    val selectedNode = graph.nodes.singleOrNull { it.id == selection.stageId }
    val picked = if (pinned) {
        val resolved = graph.resolved && graph.inputRevision != null && selectedNode?.sdkStage != null
        check(selection.stageId == null || resolved) {
            "Resolve the exact stage and its declared inputs before running it."
        }
        IntellijAssetPipeline.StageChoice(selection.stageId, selectedNode?.label ?: "Whole pipeline")
    } else {
        requests.choose(title, stages) { it.label } ?: return
    }
    val (stageId, label, anchorSlot) = picked
    val target = selection.target
    val fixed = asset?.let { view -> anchorSlot?.let { it to view.asset } }
    val inputs = pipelineInputs(requests, target, entry.id, graph, stageId, fixed, selection.inputBindings) ?: return
    val action = if (stageId == null) "pipeline.run" else "pipeline.stage"
    val node = graph.nodes.singleOrNull { it.id == stageId }
    val review = listOfNotNull(
        "Run $label at ${graph.revision}?",
        "Pipeline · ${entry.id} · ${selection.pipeline.identity}",
        "Target · ${target.module} · ${target.target}",
        (node?.sdkStage?.profile ?: graph.profile ?: selection.profile)?.let { "Profile · $it" },
        node?.let(::stageSummary),
    ) + inputs.map { (slot, receipt) -> "$slot · ${receipt.receiptId} · ${receipt.identity}" }
    requests.review(target.workspace, action, target.graphFingerprint, review.joinToString("\n"))?.let { grant ->
        val reviewed =
            selection.copy(
                stageId = stageId,
                graphRevision = selection.graphRevision ?: graph.revision.takeIf { graph.inputRevision != null },
                inputBindings = inputs,
                grant = grant,
            )
        showPipelineEvidence(reviewed, entry.name, requests, views)
    }
}

private suspend fun showPipelineEvidence(
    selection: PipelineRequest,
    name: String,
    requests: IntellijRequests,
    views: IntellijEvidenceViews,
) {
    val last = AtomicReference<PipelineRun>()
    try {
        last.set(
            requests.run<PipelineRun>(
                "Run $name",
                selection,
                observe = { update -> update.snapshot?.let { last.set(decode<PipelineRun>(it)) } },
                send = SargaWorkflowServer::runPipeline,
            ),
        )
    } finally {
        last.get()?.takeIf { it.states.isNotEmpty() || it.evidence.isNotEmpty() || it.diagnostics.isNotEmpty() }?.let {
            val receipts =
                (
                    it.evidence +
                        it.stageReceipts
                            .orEmpty()
                            .values
                            .flatten()
                ).distinctBy { receipt -> receipt.receiptId ?: receipt.uri.toString() }
            val evidence =
                IntellijEvidenceViews.describe(
                    selection.pipeline,
                    it.states.mapValues { state -> state.value.name },
                    it.diagnostics,
                    receipts,
                )
            val lineage = it.receiptLineage.orEmpty()
            val links =
                lineage.flatMap { item ->
                    listOf("${item.stageId} · ${item.outputId} · ${item.receipt.receiptId}") +
                        item.dependencyReceiptIds.map { id -> "  Input receipt · $id" }
                }
            withContext(NonCancellable) {
                views.show("Pipeline Evidence", (listOf(evidence) + links).joinToString("\n"))
            }
            IntellijArtefactProjection(requests, views).openPipelineReceipt(lineage)
        }
    }
}

private suspend fun pipelineInputs(
    requests: IntellijRequests,
    target: TargetRef,
    pipeline: String,
    graph: PipelineGraph,
    stageId: String?,
    fixed: Pair<String, ArtefactRef>? = null,
    pinned: Map<String, ArtefactRef>,
): Map<String, ArtefactRef>? {
    val required =
        graph.nodes
            .singleOrNull { it.id == stageId }
            ?.sdkStage
            ?.inputs
            .orEmpty()
            .filter { it.producer?.kind == "stage" }
    val inventory = if (required.isEmpty()) emptyList() else readSavedArtefacts(requests, target)
    val selected = pinned.toMutableMap()
    for (port in required) {
        val producer = checkNotNull(port.producer)
        val expected =
            mapOf(
                "availability" to "current",
                "pipelineRef" to pipeline,
                "workflowGraphRevision" to graph.revision,
                "stageId" to producer.identity,
                "workflowOutputId" to producer.outputId,
                "formatVersion" to port.version?.toString(),
            )
        val matching =
            inventory
                .filter { (ref, metadata) ->
                    ref.receiptId != null && ref.format == port.type &&
                        expected.all { (key, value) -> metadata[key] == value }
                }.map { it.ref }
        check(matching.isNotEmpty()) { "Run ${producer.identity} to save a matching receipt for ${port.id}." }
        val existing = fixed?.takeIf { it.first == port.id }?.second ?: pinned[port.id]
        selected[port.id] =
            if (existing != null) {
                checkNotNull(
                    matching.singleOrNull {
                        it.receiptId == existing.receiptId && it.identity == existing.identity
                    },
                ) { "The saved input for ${port.id} changed. Review the current pipeline." }
            } else {
                requests.choose("Saved input for ${port.id}", matching) { "${it.format} · ${it.identity} · ${it.uri}" }
                    ?: return null
            }
    }
    return selected
}

private fun pipelineSummary(graph: PipelineGraph, selected: PipelineNode? = null): String =
    buildString {
        appendLine("${if (graph.resolved) "Resolved" else "Authored"} graph · ${graph.revision}")
        selected?.let { appendLine("Selected stage · ${it.id} · ${it.label}") }
        val labels = graph.nodes.associate { it.id to it.label }
        graph.nodes.forEach {
            appendLine()
            appendLine(stageSummary(it))
        }
        appendLine("\nStage dependencies")
        graph.dependencies.forEach { (node, parents) ->
            parents.forEach { appendLine("${labels[it] ?: it} → ${labels[node] ?: node}") }
        }
        appendLine("\nTyped handoffs")
        graph.handoffs.forEach {
            val origin = "${labels[it.fromNode]}.${it.fromSlot}"
            val destination = "${labels[it.toNode]}.${it.toSlot}"
            appendLine("$origin → $destination · ${it.contract.orEmpty()}")
        }
        if (graph.exports.orEmpty().isNotEmpty()) appendLine("\nPipeline outputs")
        graph.exports.orEmpty().forEach { export ->
            val output = listOfNotNull(export.producer.identity, export.producer.outputId).joinToString(".")
            appendLine(listOfNotNull(export.id, output, export.destination).joinToString(" · "))
        }
        graph.diagnostics.forEach { appendLine("${it.code} · ${it.message}") }
    }

private fun stageSummary(stage: PipelineNode): String =
    buildString {
        appendLine(stage.label)
        val native = stage.sdkStage
        if (native == null) {
            stage.inputTypes.forEach { (slot, type) -> appendLine("  Input $slot · $type") }
            stage.outputTypes.forEach { (slot, type) -> appendLine("  Output $slot · $type") }
        } else {
            val tool =
                listOfNotNull(
                    "${native.operation}@${native.operationVersion}",
                    native.executor,
                    native.tool,
                    native.profile,
                )
            appendLine("  " + tool.joinToString(" · "))
            native.location?.let {
                appendLine("  " + listOfNotNull(it.file, it.line, it.column).joinToString(":"))
            }
            native.inputs.forEach { appendLine("  Input ${slotSummary(it)}") }
            native.outputs.forEach { appendLine("  Output ${slotSummary(it)}") }
        }
        stage.parameterTypes.orEmpty().forEach { (slot, type) -> appendLine("  Parameter $slot · $type") }
        stage.destination?.let { appendLine("  Output destination $it") }
    }

private fun slotSummary(slot: PipelineSlot): String {
    val type = slot.version?.let { "${slot.type}@$it" } ?: slot.type
    val producer =
        slot.producer?.let {
            "${it.kind} " + listOfNotNull(it.identity, it.outputId).joinToString(".")
        }
    return listOfNotNull(slot.id, type, slot.shape, producer).joinToString(" · ")
}

private suspend fun applyAssetRecipe(
    view: AssetView,
    target: TargetRef,
    requests: IntellijRequests,
    views: IntellijEvidenceViews,
    reviewed: AssetRecipe? = null,
) {
    val recipes = view.recipes.orEmpty()
    val eligible = recipes.filter { it.prerequisites.isEmpty() }
    check(eligible.isNotEmpty()) {
        (recipes.flatMap { it.prerequisites } + view.diagnostics)
            .joinToString("\n") { it.message }
            .ifBlank { "The SDK has no eligible recipe for this saved asset." }
    }
    val recipe = reviewed ?: requests.choose("SDK Asset Recipe", eligible) {
        "${it.id} · ${it.profile} · ${it.destination}"
    }
        ?: return
    val native =
        recipe.native
            ?.let { selected ->
                listOfNotNull(
                    "Source asset · ${selected.source.receiptId} · ${selected.source.digest}",
                    "Unreal project · ${selected.project.receiptId} · ${selected.project.digest}",
                    selected.prior?.let { "Prior asset · ${it.receiptId} · ${it.digest}" },
                    "Destination · ${selected.packagePath}",
                    "Settings schema · ${selected.settingsSchema}",
                )
            }.orEmpty()
    val details =
        listOfNotNull(
            "Apply this SDK asset recipe?",
            view.asset.uri.toString(),
            view.asset.receiptId,
            view.asset.identity,
            "${recipe.id} · ${recipe.revision}",
            recipe.profile,
            recipe.destination,
        ) + native + recipe.inputs.map { "Input · ${slotSummary(it)}" } +
            recipe.outputs.map { "Output · ${slotSummary(it)}" } +
            recipe.settings.map { (name, value) -> "$name = $value" }
    val grant =
        requests.review(target.workspace, "asset.convert", target.graphFingerprint, details.joinToString("\n"))
            ?: return
    val result =
        requests.run<AssetView>(
            "Apply Sarga asset recipe",
            AssetConversion(view.asset, target, recipe.id, null, grant, recipe),
            send = SargaWorkflowServer::convert,
        )
    views.show("Converted Asset", assetSummary(result))
}

private fun assetSummary(view: AssetView): String =
    buildString {
        val related = view.dependencies + view.usedBy + view.variants + view.previews
        appendLine(IntellijEvidenceViews.describe(view.asset, view.metadata + view.settings, view.diagnostics, related))
        view.provenance?.let { provenance ->
            provenance.sources.forEach { appendLine("Source · $it") }
            provenance.graphUsages.forEach { appendLine("Workflow · $it") }
            provenance.dependencies.forEach {
                appendLine(
                    "Input · ${it.receiptId} · ${it.availability} · ${it.digest.orEmpty()}",
                )
            }
            provenance.derivedVariants.forEach {
                appendLine("Derived output · ${it.receiptId} · ${it.availability} · ${it.digest.orEmpty()}")
            }
            if (!provenance.dependencyCatalogueAvailable) appendLine("Some dependency revisions are unavailable.")
            if (!provenance.derivedVariantsComplete) appendLine("The SDK returned a partial derived output inventory.")
        }
    }

private fun storyboardSummary(board: StoryboardView): String =
    buildString {
        val fields =
            buildMap {
                put("Revision", board.revision)
                board.timing?.clock?.let {
                    put("Clock", "${it.ticksPerSecond} ticks per second · origin ${it.originTick}")
                }
                board.sdkIdentity?.let {
                    put("Board", it.id)
                    put("Type", it.kind)
                    put("Subject", it.subject)
                    it.source?.let { source -> put("Source", source.toString()) }
                }
            }
        append(IntellijEvidenceViews.describe(board.board, fields, board.diagnostics, board.outputs))
        val groups = board.groups.orEmpty().associateBy { it.id }
        for (shot in board.shots) {
            appendLine()
            appendLine(shot.title)
            val timing =
                listOfNotNull(
                    shot.start?.let { "Start $it" },
                    shot.length?.let { "Hold $it" },
                    shot.resolvedRange?.let { "Ticks ${it.start} to ${it.endExclusive} (exclusive)" },
                )
            val cuePositions = shot.resolvedCues.map { cue -> "${cue.cueId} · ${cue.trackId} · tick ${cue.tick}" }
            val memberships =
                groups.values.filter { shot.id in it.entries }.map {
                    listOfNotNull(groups[it.parent]?.title, it.title).joinToString(" / ")
                }
            val media = shot.media.map { "${it.format} · ${it.receiptId ?: it.uri}" }
            val details =
                memberships + timing + cuePositions + shot.annotations + shot.cues + shot.cueTiming.orEmpty() + media
            details.forEach { appendLine(it) }
        }
    }

private suspend fun produceStoryboard(
    board: StoryboardView,
    target: TargetRef,
    requests: IntellijRequests,
    views: IntellijEvidenceViews,
) {
    val scopes = listOf(null to "Whole board") + board.shots.map { it.id to it.title }
    val (shot, label) = requests.choose("Storyboard Production Scope", scopes) { it.second } ?: return
    val choices =
        requests.query<List<StoryboardAction>>(
            StoryboardActionQuery(board.board, shot),
            SargaWorkflowServer::storyboardActions,
        )
    val eligible = choices.filter { it.prerequisites.isEmpty() }
    check(eligible.isNotEmpty()) {
        choices
            .flatMap { it.prerequisites }
            .joinToString("\n") { it.message }
            .ifBlank { "The installed SDK has no production action for this storyboard selection." }
    }
    val action =
        requests.choose("SDK Storyboard Action", eligible) {
            "${it.id} · ${it.profile} · ${it.producingTarget}"
        } ?: return
    val details =
        listOfNotNull(
            board.title,
            board.revision,
            label,
            action.id,
            action.revision,
            action.profile,
            action.producingTarget,
            action.review?.sequenceId?.let { "Sequence $it" },
        )
    requests.review(target.workspace, "storyboard.run", target.graphFingerprint, details.joinToString("\n"))?.let {
        storyboardEvidence(StoryboardProductionRequest(board.board, action, it), requests, views)
    }
}

private suspend fun storyboardEvidence(
    request: StoryboardProductionRequest,
    requests: IntellijRequests,
    views: IntellijEvidenceViews,
) {
    val evidence = java.util.concurrent.ConcurrentHashMap<String, ArtefactRef>()
    try {
        val outputs =
            requests.run<List<ArtefactRef>>(
                "Produce Storyboard",
                request,
                observe = { event -> event.outputs.forEach { evidence[it.receiptId ?: it.uri.toString()] = it } },
                send = SargaWorkflowServer::produceBoard,
            )
        outputs.forEach { evidence[it.receiptId ?: it.uri.toString()] = it }
    } finally {
        if (evidence.isNotEmpty()) {
            withContext(NonCancellable) {
                views.show(
                    "Storyboard Outputs",
                    IntellijEvidenceViews.describe(request.board, related = evidence.values.toList()),
                )
            }
        }
    }
}
