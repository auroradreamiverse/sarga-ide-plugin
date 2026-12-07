package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffTool
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceRunEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.net.URI

/** Identifies the selected subject and its expected workspace revision, when known by the editor. */
internal data class ActionContextSelection(
    val subject: ActionContextSubject?,
    val workspace: WorkspaceRef? = null,
)

/** Contains one editor selection. The server verifies exclusivity at the wire boundary. */
internal data class ActionContextSubject(
    val resource: URI? = null,
    val source: ActionContextSource? = null,
    val target: TargetRef? = null,
    val evidence: ActionEvidenceSelection? = null,
    val workflow: ActionWorkflowSelection? = null,
)

/** Holds one exact reference selected in a creative view. */
internal data class ActionEvidenceSelection(
    val storyboard: StoryboardActionQuery? = null,
    val asset: ArtefactRef? = null,
    val result: ArtefactRef? = null,
    val frame: SavedMediaFrame? = null,
) {
    fun validSavedFrame(): Boolean {
        val saved = frame ?: return true
        return !result?.receiptId.isNullOrBlank() &&
            saved.ordinal >= 0 && listOfNotNull(saved.pass, saved.profile, saved.product).none(String::isBlank)
    }
}

/** Holds one selected pipeline, test, run or active operation. */
internal data class ActionWorkflowSelection(
    val pipeline: PipelineContextSelection? = null,
    val pipelineSource: PipelineSourceSelection? = null,
    val test: TestContextSelection? = null,
    val testResult: TestCaseResult? = null,
    val run: RunRef? = null,
    val operationId: String? = null,
)

internal data class PipelineContextSelection(
    val request: PipelineRequest,
    val graph: PipelineGraph? = null,
)

internal data class TestContextSelection(
    val test: TestCaseRef,
    val build: TestBuildSelection? = null,
    val suite: Boolean = false,
)

internal data class ActionContextSource(
    val uri: URI?,
    val version: Int?,
    val range: Range?,
)

/** Pins available actions to the server's current project, resource and source revision. */
internal data class ActionContextResult(
    val scope: ActionContextScope,
    val actions: List<ContextualAction>,
)

internal data class ActionContextScope(
    val workspace: WorkspaceRef?,
    val resource: URI?,
    val source: SourceSpan?,
    val module: String?,
    val preferredTarget: TargetRef?,
    val evidence: ActionEvidenceSelection? = null,
    val workflow: ActionWorkflowSelection? = null,
)

/** An editor action and its relevant choices. A diagnostic explains an unavailable action. */
internal data class ContextualAction(
    val id: String,
    val label: String,
    val candidates: List<ContextualActionCandidate>,
    val diagnostic: Diagnostic? = null,
)

/** Carries the existing typed selections needed to review an action in the editor. */
internal data class ContextualActionCandidate(
    val label: String,
    val target: TargetRef? = null,
    val buildAction: BuildAction? = null,
    val destination: RunDestination? = null,
    val entryId: String? = null,
    val sourceEntry: SourceRunEntry? = null,
    val role: String? = null,
    val requiresGradlePreparation: Boolean = false,
    val preparationFingerprint: String? = null,
    val diagnostic: Diagnostic? = null,
    val evidence: ContextualEvidenceChoice? = null,
    val workflow: ContextualWorkflowChoice? = null,
    val nativeEntryLocation: SourceSpan? = null,
)

internal data class ContextualEvidenceChoice(
    val ref: ArtefactRef,
    val shotId: String? = null,
    val storyboardAction: StoryboardAction? = null,
    val assetRecipe: AssetRecipe? = null,
    val media: MediaRequest? = null,
    val mediaView: MediaView? = null,
    val nativeMedia: MediaHandoffSelection? = null,
    val nativeTool: MediaHandoffTool? = null,
    val delivery: DeliveryRequest? = null,
    val deliveryChannel: DeliveryChannel? = null,
)

internal data class ContextualWorkflowChoice(
    val pipeline: PipelineRequest? = null,
    val pipelineSource: PipelineSourceSelection? = null,
    val pipelineFormat: PipelineSourceFormat? = null,
    val pipelineWorkspace: WorkspaceRef? = null,
    val test: TestContextSelection? = null,
    val testResult: TestCaseResult? = null,
    val run: RunRef? = null,
    val runResults: ContextualRunResults? = null,
    val debugger: DebugSessionRef? = null,
    val active: ActiveWorkflowView? = null,
    val artefacts: List<ArtefactRef> = emptyList(),
    val logUris: List<URI> = emptyList(),
    val runtime: RuntimeObservation? = null,
    val capture: RuntimeCaptureOption? = null,
    val sourceReceipts: ArtefactQuery? = null,
    val sourcePipelines: SourcePipelineQuery? = null,
    val presentationWorkspace: WorkspaceRef? = null,
    val presentationBoard: aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef? = null,
)

internal data class ContextualRunResults(
    val operationId: String?,
    val phase: OperationPhase?,
    val outputs: List<ArtefactRef>,
    val logs: List<ArtefactRef>,
    val liveLogs: List<URI>,
    val sharedLogs: Boolean,
)
