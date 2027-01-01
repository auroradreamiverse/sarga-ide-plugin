package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchy
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementSet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSettings
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersionDraft
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersionEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModulePlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceInventoryChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.platform.lsp.api.Lsp4jClient
import com.intellij.platform.lsp.api.Lsp4jServer
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture

internal data class ProjectChange(
    val root: URI,
    val project: ProjectSnapshot?,
    val needsImport: Boolean,
    val presentation: PresentationWorkspaceSnapshot? = null,
)

internal data class OpenProject(
    val root: URI,
)

internal data class Confirmed<T>(
    val selection: T,
    val grant: ActionGrant,
)

internal data class WorkflowInput<T>(
    val input: T,
    val progressToken: String,
)

internal data class RuntimeTool(
    val run: RunRef,
    val tool: String,
    val grant: ActionGrant,
)

internal data class BoardList(
    val target: TargetRef,
    val cursor: String?,
)

internal data class SavedPipelineList(
    val target: TargetRef,
    val cursor: String?,
    val savedYamlOnly: Boolean = true,
)

internal data class ShotPreview(
    val board: ArtefactRef,
    val id: String,
    val time: Duration,
    val media: ArtefactRef?,
)

internal data class SargaReply<T>(
    val value: T?,
    val diagnostics: List<Diagnostic>,
    val phase: OperationPhase? = null,
)

internal class SargaLspClient(
    handler: LspServerNotificationsHandler,
    private val adapter: IntellijAdapter,
    requests: IntellijRequests,
) : Lsp4jClient(object : LspServerNotificationsHandler by handler {
    override fun notifyProgress(params: ProgressParams) {
        if (!params.token.isLeft || !params.value.isRight || !requests.progress(params.token.left, params.value.right)) {
            handler.notifyProgress(params)
        }
    }
}) {
    @JsonNotification("sarga/projectChanged")
    fun projectChanged(change: ProjectChange) = adapter.projectChanged(change, fromLanguageServer = true)

    @JsonNotification("sarga/inventoryChanged")
    fun inventoryChanged(change: WorkspaceInventoryChange) = adapter.inventoryChanged(change)
}

internal interface SargaRuntimeServer : SargaWorkflowServer {
    @JsonRequest("sarga/runtime/compare")
    fun compareCaptures(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/runtime/openSavedInsights")
    fun openSavedInsights(request: JsonElement): CompletableFuture<JsonObject>
}

@Suppress("TooManyFunctions")
internal // LSP4J declares each editor workflow request on this service.
interface SargaWorkflowServer : Lsp4jServer {
    @JsonRequest("sarga/actions/context")
    fun actionContext(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/authoring/formatModules")
    fun formatModules(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/authoring/editContext")
    fun authoringEditContext(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/authoring/editPreview")
    fun authoringEditPreview(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/project/open")
    fun openProject(request: OpenProject): CompletableFuture<SargaReply<ProjectSnapshot>>

    @JsonRequest("sarga/project/current")
    fun currentProject(request: WorkspaceRef): CompletableFuture<SargaReply<ProjectSnapshot>>

    @JsonRequest("sarga/project/buildHierarchy")
    fun buildHierarchy(workspace: WorkspaceRef): CompletableFuture<SargaReply<BuildHierarchy>>

    @JsonRequest("sarga/project/buildItemSource")
    fun buildItemSource(query: BuildItemSourceQuery): CompletableFuture<SargaReply<SourceSpan>>

    @JsonRequest("sarga/project/measurements")
    fun measurements(query: BuildMeasurementQuery): CompletableFuture<SargaReply<BuildMeasurementSet>>

    @JsonRequest("sarga/build/reviewItem")
    fun reviewBuildItem(query: BuildItemReviewQuery): CompletableFuture<SargaReply<BuildItemReview>>

    @JsonRequest("sarga/run/reviewItem")
    fun reviewRunItem(query: BuildItemReviewQuery): CompletableFuture<SargaReply<BuildItemReview>>

    @JsonRequest("sarga/build/validate")
    fun validateBuild(request: BuildRequest): CompletableFuture<SargaReply<List<Diagnostic>>>

    @JsonRequest("sarga/project/select")
    fun selectTarget(request: TargetRef): CompletableFuture<SargaReply<TargetModel>>

    @JsonRequest("sarga/project/types")
    fun projectTypes(): CompletableFuture<SargaReply<ScaffoldProjectCatalogue>>

    @JsonRequest("sarga/project/moduleChoices")
    fun moduleChoices(workspace: WorkspaceRef): CompletableFuture<SargaReply<ScaffoldModuleContext>>

    @JsonRequest("sarga/project/reviewModule")
    fun reviewModule(selection: ScaffoldModuleSelection): CompletableFuture<SargaReply<ScaffoldModulePlan>>

    @JsonRequest("sarga/project/createModule")
    fun createModule(approval: ScaffoldModuleApproval): CompletableFuture<SargaReply<URI>>

    @JsonRequest("sarga/project/reviewNew")
    fun reviewNewProject(selection: ScaffoldProjectSelection): CompletableFuture<SargaReply<ScaffoldProjectReview>>

    @JsonRequest("sarga/project/createNew")
    fun createNewProject(approval: ScaffoldProjectApproval): CompletableFuture<SargaReply<URI>>

    @JsonRequest("sarga/project/settings")
    fun projectSettings(workspace: WorkspaceRef): CompletableFuture<SargaReply<ProjectSettings>>

    @JsonRequest("sarga/project/previewToolVersion")
    fun previewToolVersion(draft: ProjectToolVersionDraft): CompletableFuture<SargaReply<ProjectToolVersionEdit>>

    @JsonRequest("sarga/project/refresh")
    fun refreshProject(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/project/prepareAction")
    fun prepareAction(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/build/actions")
    fun buildActions(target: TargetRef): CompletableFuture<SargaReply<List<BuildAction>>>

    @JsonRequest("sarga/build/destinationActions")
    fun destinationBuildActions(query: DestinationBuildQuery): CompletableFuture<SargaReply<List<BuildAction>>>

    @JsonRequest("sarga/build/start")
    fun build(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/run/authored")
    fun runAuthored(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/run/destinationOptions")
    fun destinationOptions(query: RunDestinationQuery): CompletableFuture<SargaReply<List<RunDestination>>>

    @JsonRequest("sarga/run/buildAndRun")
    fun buildAndRun(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/run/existing")
    fun runExisting(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/run/rerun")
    fun rerun(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/run/stop")
    fun stop(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/debug/launch")
    fun launchDebug(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/debug/launchSaved")
    fun launchSavedDebug(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/debug/detach")
    fun detachDebug(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/operations/cancel")
    fun cancelOperation(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/runtime/inspect")
    fun inspect(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/runtime/capture")
    fun capture(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/runtime/openNative")
    fun runtimeTool(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/artefacts/list")
    fun artefacts(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/artefacts/projectResults")
    fun projectResults(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/artefacts/open")
    fun artefact(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/artefacts/project")
    fun projectArtefact(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/discover")
    fun pipelines(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/list")
    fun listedPipelines(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/graph")
    fun pipelineGraph(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/sourceUses")
    fun sourcePipelines(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/inspectSource")
    fun inspectPipelineSource(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/validateSource")
    fun validatePipelineSource(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/previewConversion")
    fun previewPipelineConversion(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/convertSource")
    fun convertPipelineSource(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/run")
    fun runPipeline(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/listRuns")
    fun listSharedPipelineRuns(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/pipelines/observeRun")
    fun observeSharedPipelineRun(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/assets/search")
    fun assets(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/assets/inspect")
    fun asset(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/assets/convert")
    fun convert(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/list")
    fun storyboards(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/project")
    fun projectStoryboards(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/project/openPresentation")
    fun openPresentationProject(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/board")
    fun presentationBoard(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/presentation")
    fun presentationView(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/timeline")
    fun presentationTimeline(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/playback")
    fun presentationPlayback(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/exportPlan")
    fun presentationExportPlan(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/export")
    fun presentationExport(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/receipt")
    fun storyboardReceipt(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/open")
    fun storyboard(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/shotPreview")
    fun shotPreview(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/actions")
    fun storyboardActions(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/produce")
    fun produceBoard(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/storyboards/run")
    fun runBoard(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/media/preview")
    fun preview(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/media/renderOptions")
    fun renderOptions(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/media/handoffPlan")
    fun mediaHandoff(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/media/handoffOpen")
    fun openMedia(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/media/render")
    fun render(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/creative/openNative")
    fun openNative(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/tests/discover")
    fun tests(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/tests/discoverBuild")
    fun testsForBuild(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/tests/retained")
    fun retainedTests(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/tests/run")
    fun runTests(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/tests/rerun")
    fun rerunTest(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/tests/compare")
    fun compareTests(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/delivery/channels")
    fun channels(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/delivery/prepare")
    fun prepareDelivery(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/delivery/submit")
    fun submitDelivery(request: JsonElement): CompletableFuture<JsonObject>

    @JsonRequest("sarga/delivery/status")
    fun deliveryStatus(request: JsonElement): CompletableFuture<JsonObject>
}
