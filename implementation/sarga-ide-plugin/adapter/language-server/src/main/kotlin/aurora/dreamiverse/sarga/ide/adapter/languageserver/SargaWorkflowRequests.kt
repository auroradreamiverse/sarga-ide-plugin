package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestMatrixQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaOpen
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderOptionsQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeInsightsPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.VerificationClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment
import java.net.URI
import java.time.Duration

/** JSON-RPC extension on the same connection as the standard LSP methods. */
@JsonSegment("sarga")
internal class SargaWorkflowRequests(
    private val clients: SargaClientComposition,
    private val workspaces: SargaWorkspaceService,
    private val operations: WorkflowOperations,
) {
    @JsonRequest("project/open")
    fun openProject(request: OpenProject) = operations.read { workspaces.open(request.root) }

    @JsonRequest("project/current")
    fun currentProject(request: WorkspaceRef) = operations.read { workspaces.current(request) }

    @JsonRequest("project/refresh")
    fun refreshProject(request: WorkflowRequest<ActionGrant>) = operations.run(request.progressToken, accepted = { imported ->
        workspaces.accept(imported)
        imported.active?.let(workspaces::select)
    }) {
        workspace(request.input.workspace) { Result.success(clients.project.refresh(request.input.workspace, request.input)) }
    }

    @JsonRequest("project/select")
    fun selectTarget(request: TargetRef) = operations.read { workspaces.select(request) }

    @JsonRequest("project/starters")
    fun projectStarters(query: ScaffoldStarterQuery) =
        operations.read { workspace(query.workspace) { clients.project.starters(query) } }

    @JsonRequest("project/preview")
    fun previewProject(request: ScaffoldRequest) = operations.read {
        workspace(request.workspace) { clients.project.preview(request) }
    }

    @JsonRequest("project/create")
    fun createProject(request: Confirmed<ScaffoldPlan>) = operations.read {
        workspace(request.selection.workspace) { clients.project.create(request.selection, request.grant) }
    }

    @JsonRequest("build/actions")
    fun buildActions(request: TargetRef) =
        operations.read { target(request) { clients.execution.buildCatalogue.actions(request) } }

    @JsonRequest("build/validate")
    fun validate(request: BuildRequest) = operations.read { target(request.target) { clients.execution.validate(request) } }

    @JsonRequest("build/start")
    fun build(request: WorkflowRequest<BuildRequest>) = launch(request, { it.target }, clients.execution::build)

    @JsonRequest("run/destinations")
    fun destinations(request: TargetRef) = operations.read { target(request) { clients.execution.destinations(request) } }

    @JsonRequest("run/destinationOptions")
    fun destinationOptions(query: RunDestinationQuery) =
        operations.read { target(query.target) { clients.execution.runCatalogue.destinationOptions(query) } }

    @JsonRequest("run/buildAndRun")
    fun buildAndRun(request: WorkflowRequest<BuildRunRequest>) = launch(request, { it.build.target }, clients.execution::buildAndRun)

    @JsonRequest("run/existing")
    fun runExisting(request: WorkflowRequest<LaunchRequest>) = launch(request, { it.target }, clients.execution::runExisting)

    @JsonRequest("run/rerun")
    fun rerun(request: WorkflowRequest<Confirmed<RunRef>>) = launch(request, { it.selection.build.target }) {
        clients.execution.rerun(it.selection, it.grant)
    }

    @JsonRequest("run/stop")
    fun stop(request: RunRef) = operations.read { target(request.build.target) { clients.execution.stop(request) } }

    @JsonRequest("debug/launch")
    fun launchDebug(request: WorkflowRequest<DebugLaunchSelection>) = launch(request, { it.request.build.target }) {
        clients.execution.debugGame(it.request, it.role)
    }

    @JsonRequest("debug/attach")
    fun attachDebug(request: WorkflowRequest<DebugRequest>) = launch(request, { it.run.build.target }, { clients.execution.attach(it) })

    @JsonRequest("debug/observe")
    fun observeDebug(request: WorkflowRequest<DebugSessionRef>) =
        launch(request, { it.run.build.target }, clients.execution::observeDebug)

    @JsonRequest("debug/command")
    fun debugCommand(request: DebugCommand) = operations.read {
        target(request.run.build.target) { clients.execution.debug(request) }
    }

    @JsonRequest("debug/detach")
    fun detachDebug(request: RunRef) = operations.read {
        target(request.build.target) { clients.execution.detach(request) }
    }

    @JsonRequest("runtime/insightsPlan")
    fun insightsPlan(ref: ArtefactRef) = operations.read {
        target(ref.target) { clients.execution.insightsPlan(ref) }
    }

    @JsonRequest("runtime/insightsOpen")
    fun insightsOpen(request: WorkflowRequest<Confirmed<RuntimeInsightsPlan>>) = launch(request, { it.selection.receipt.target }) {
        clients.execution.openInsights(it.selection, it.grant)
    }

    @JsonRequest("runtime/inspect")
    fun inspect(request: InspectionQuery) = operations.read {
        target(request.run.build.target) { clients.execution.inspect(request) }
    }

    @JsonRequest("runtime/capture")
    fun capture(request: WorkflowRequest<CaptureRequest>) = launch(request, { it.query.run.build.target }, clients.execution::capture)

    @JsonRequest("runtime/compare")
    fun compareCaptures(request: Comparison<RuntimeCapture>) = operations.read {
        target(request.before.run.build.target) { clients.execution.compareCaptures(request.before, request.after) }
    }

    @JsonRequest("runtime/openNative")
    fun openRuntimeTool(request: RuntimeToolSelection) = operations.read {
        target(request.run.build.target) { clients.execution.openNative(request.run, request.tool, request.grant) }
    }

    @JsonRequest("artefacts/list")
    fun artefacts(request: ArtefactQuery) = operations.read { creative(request.target) { it.artefacts(request) } }

    @JsonRequest("artefacts/open")
    fun openArtefact(request: ArtefactRef) = operations.read { creative(request.target) { it.open(request) } }

    @JsonRequest("pipelines/discover")
    fun pipelines(request: PipelineQuery) = operations.read { creative(request.target) { it.discoverPipelines(request) } }

    @JsonRequest("pipelines/graph")
    fun pipelineGraph(request: PipelineRequest) = operations.read { creative(request.target) { it.pipeline(request) } }

    @JsonRequest("pipelines/run")
    fun runPipeline(request: WorkflowRequest<PipelineRequest>) = operations.run(request.progressToken) {
        creative(request.input.target) { Result.success(it.runPipeline(request.input)) }
    }

    @JsonRequest("assets/search")
    fun assets(request: AssetQuery) = operations.read { creative(request.target) { it.assets(request) } }

    @JsonRequest("assets/inspect")
    fun asset(request: ArtefactRef) = operations.read { creative(request.target) { it.asset(request) } }

    @JsonRequest("assets/convert")
    fun convert(request: WorkflowRequest<AssetConversion>) = operations.run(request.progressToken) {
        creative(request.input.target) { Result.success(it.convert(request.input)) }
    }

    @JsonRequest("assets/compare")
    fun compareAssets(request: Comparison<AssetView>) = operations.read {
        creative(request.before.asset.target) { it.compareAssets(request.before, request.after) }
    }

    @JsonRequest("storyboards/list")
    fun storyboards(request: BoardList) = operations.read { creative(request.target) { it.boards(request.target, request.cursor) } }

    @JsonRequest("storyboards/open")
    fun storyboard(request: ArtefactRef) = operations.read { creative(request.target) { it.board(request) } }

    @JsonRequest("storyboards/timeline")
    fun storyboardTimeline(request: StoryboardTimelineQuery) =
        operations.read { creative(request.board.target) { it.resolveTimeline(request) } }

    @JsonRequest("storyboards/shot")
    fun shot(request: ShotSelection) = operations.read { creative(request.board.target) { it.shot(request.board, request.id) } }

    @JsonRequest("storyboards/shotAt")
    fun shotAt(request: BoardTime) = operations.read { creative(request.board.target) { it.shotAt(request.board, request.time) } }

    @JsonRequest("storyboards/shotPreview")
    fun shotPreview(request: ShotPreview) =
        operations.read {
            creative(request.board.target) { it.shotPreview(request.board, request.id, request.time, request.media) }
        }

    @JsonRequest("storyboards/actions")
    fun storyboardActions(request: StoryboardActionQuery) =
        operations.read {
            creative(request.board.target) { it.storyboardActions(request) }
        }

    @JsonRequest("storyboards/produce")
    fun produceBoard(request: WorkflowRequest<StoryboardProductionRequest>) =
        operations.run(request.progressToken) {
            creative(request.input.board.target) { Result.success(it.produceBoard(request.input)) }
        }

    @JsonRequest("storyboards/run")
    fun runBoard(request: WorkflowRequest<Confirmed<ArtefactRef>>) = operations.run(request.progressToken) {
        creative(request.input.selection.target) { Result.success(it.runBoard(request.input.selection, request.input.grant)) }
    }

    @JsonRequest("media/preview")
    fun preview(request: MediaRequest) = operations.read { creative(request.target) { it.preview(request) } }

    @JsonRequest("media/seek")
    fun seek(request: MediaTime) = operations.read { creative(request.view.source.target) { it.seek(request.view, request.time) } }

    @JsonRequest("media/compare")
    fun compareMedia(request: Comparison<MediaView>) = operations.read {
        creative(request.before.source.target) { it.compareMedia(request.before, request.after) }
    }

    @JsonRequest("media/renderOptions")
    fun renderOptions(request: MediaRenderOptionsQuery) =
        operations.read { creative(request.target) { it.renderOptions(request) } }

    @JsonRequest("media/savedFrame")
    fun savedFrame(request: SavedMediaSelection) = operations.read {
        creative(request.source.target) { it.savedFrame(request) }
    }

    @JsonRequest("media/planOpen")
    fun planMediaOpen(request: MediaHandoffQuery) = operations.read {
        creative(request.selection.source.target) { it.planMediaOpen(request) }
    }

    @JsonRequest("media/openReviewed")
    fun openReviewedMedia(request: ReviewedMediaOpen) = operations.read {
        creative(request.plan.query.selection.source.target) { it.openReviewedMedia(request) }
    }

    @JsonRequest("media/render")
    fun render(request: WorkflowRequest<MediaRequest>) = operations.run(request.progressToken) {
        creative(request.input.target) { Result.success(it.render(request.input)) }
    }

    @JsonRequest("creative/openNative")
    fun openNative(request: Confirmed<ArtefactRef>) = operations.read {
        creative(request.selection.target) { it.openNative(request.selection, request.grant) }
    }

    @JsonRequest("tests/discover")
    fun tests(request: TargetRef) = operations.read { testing(request) { it.discover(request) } }

    @JsonRequest("tests/discoverBuild")
    fun testsForBuild(build: ArtefactRef) = operations.read {
        testing(build.target) { it.discover(checkNotNull(build.target), build) }
    }

    @JsonRequest("tests/openMatrix")
    fun openTestMatrix(request: TestMatrixQuery) = operations.read {
        testing(request.matrixReceipt.target) { it.openMatrix(request) }
    }

    @JsonRequest("tests/run")
    fun runTests(request: WorkflowRequest<TestRunRequest>) = operations.run(request.progressToken) {
        testing(request.input.cases.firstOrNull()?.target) { Result.success(it.run(request.input)) }
    }

    @JsonRequest("tests/rerun")
    fun rerunTest(request: WorkflowRequest<Confirmed<TestCaseResult>>) = operations.run(request.progressToken) {
        testing(request.input.selection.test.target) { Result.success(it.rerun(request.input.selection, request.input.grant)) }
    }

    @JsonRequest("tests/compare")
    fun compareResults(request: ResultComparison) = operations.read {
        testing(request.before.target) { it.compare(request) }
    }

    @JsonRequest("delivery/channels")
    fun channels(request: TargetRef) = operations.read { delivery(request) { it.channels(request) } }

    @JsonRequest("delivery/prepare")
    fun prepareDelivery(request: DeliveryRequest) = operations.read { delivery(request.target) { it.prepare(request) } }

    @JsonRequest("delivery/submit")
    fun submitDelivery(request: WorkflowRequest<Confirmed<DeliveryPlan>>) = operations.run(request.progressToken) {
        delivery(request.input.selection.request.target) { Result.success(it.submit(request.input.selection, request.input.grant)) }
    }

    @JsonRequest("operations/cancel")
    fun cancel(request: CancelOperation) = operations.read { operations.cancel(request.id) }

    private fun <R, T> launch(request: WorkflowRequest<R>, select: (R) -> TargetRef?, start: (R) -> Operation<T>) =
        operations.run(request.progressToken) { target(select(request.input)) { Result.success(start(request.input)) } }

    private inline fun <T> workspace(ref: WorkspaceRef, work: () -> Result<T>): Result<T> =
        when (val current = workspaces.current(ref)) {
            is Result.Failure -> current
            is Result.Success -> work()
        }

    private inline fun <T> target(ref: TargetRef?, work: (TargetRef) -> Result<T>): Result<T> {
        if (ref == null) return workspaceFailure("workspace.target", "Choose a project target for this selection.")
        return when (val current = workspaces.requireTarget(ref)) {
            is Result.Failure -> current
            is Result.Success -> work(current.value.ref)
        }
    }

    private inline fun <T> creative(
        ref: TargetRef?,
        crossinline work: (CreativeClientApi) -> Result<T>,
    ): Result<T> = target(ref) { selected -> clients.useClients(selected) { work(it.creative) } }

    private inline fun <T> testing(
        ref: TargetRef?,
        crossinline work: (VerificationClientApi) -> Result<T>,
    ): Result<T> = target(ref) { selected -> clients.useClients(selected) { work(it.verification) } }

    private inline fun <T> delivery(
        ref: TargetRef?,
        crossinline work: (DeliveryClientApi) -> Result<T>,
    ): Result<T> = target(ref) { selected -> clients.useClients(selected) { work(it.delivery) } }
}

internal data class OpenProject(val root: URI)
internal data class Confirmed<T>(val selection: T, val grant: ActionGrant)
internal data class Comparison<T>(val before: T, val after: T)
internal data class DebugLaunchSelection(val request: BuildRunRequest, val role: String)
internal data class RuntimeToolSelection(val run: RunRef, val tool: String, val grant: ActionGrant)
internal data class BoardList(val target: TargetRef, val cursor: String? = null)
internal data class ShotSelection(val board: ArtefactRef, val id: String)
internal data class BoardTime(val board: ArtefactRef, val time: Duration)
internal data class ShotPreview(val board: ArtefactRef, val id: String, val time: Duration, val media: ArtefactRef? = null)
internal data class MediaTime(val view: MediaView, val time: Duration)
internal data class CancelOperation(val id: String)
