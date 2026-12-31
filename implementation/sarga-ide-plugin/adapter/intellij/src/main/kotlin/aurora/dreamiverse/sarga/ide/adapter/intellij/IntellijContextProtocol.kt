package aurora.dreamiverse.sarga.ide.adapter.intellij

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

internal data class IntellijActionSelection(
    val subject: IntellijActionSubject,
    val workspace: WorkspaceRef?,
)

internal data class IntellijActionSubject(
    val resource: URI? = null,
    val source: IntellijSourceSelection? = null,
    val target: TargetRef? = null,
    val evidence: IntellijEvidenceSelection? = null,
    val workflow: IntellijWorkflowSelection? = null,
)

internal data class IntellijSourceSelection(
    val uri: URI,
    val version: Int,
    val range: Range,
)

internal data class IntellijEvidenceSelection(
    val storyboard: StoryboardActionQuery? = null,
    val asset: ArtefactRef? = null,
    val result: ArtefactRef? = null,
    val frame: SavedMediaFrame? = null,
)

internal data class IntellijWorkflowSelection(
    val pipeline: IntellijPipelineSelection? = null,
    val pipelineSource: PipelineSourceSelection? = null,
    val test: IntellijContextTestSelection? = null,
    val testResult: TestCaseResult? = null,
    val run: RunRef? = null,
    val operationId: String? = null,
)

internal data class IntellijPipelineSelection(
    val request: PipelineRequest,
    val graph: PipelineGraph? = null,
)

internal data class IntellijContextTestSelection(
    val test: TestCaseRef,
    val build: TestBuildSelection? = null,
    val suite: Boolean = false,
)

internal data class IntellijActionContext(
    val scope: IntellijActionScope,
    val actions: List<IntellijContextualAction>,
)

internal data class IntellijActionScope(
    val workspace: WorkspaceRef?,
    val resource: URI?,
    val source: SourceSpan?,
    val module: String?,
    val preferredTarget: TargetRef?,
    val evidence: IntellijEvidenceSelection? = null,
    val workflow: IntellijWorkflowSelection? = null,
)

internal data class IntellijContextualAction(
    val id: String,
    val label: String,
    val candidates: List<IntellijActionCandidate>,
    val diagnostic: Diagnostic?,
)

internal data class IntellijActionCandidate(
    val label: String,
    val target: TargetRef?,
    val buildAction: BuildAction?,
    val destination: RunDestination?,
    val entryId: String?,
    val sourceEntry: SourceRunEntry?,
    val role: String?,
    val requiresGradlePreparation: Boolean,
    val preparationFingerprint: String?,
    val diagnostic: Diagnostic?,
    val evidence: IntellijEvidenceChoice?,
    val workflow: IntellijWorkflowChoice?,
    val nativeEntryLocation: SourceSpan?,
) {
    fun sameSelection(other: IntellijActionCandidate): Boolean = selectionIdentity() == other.selectionIdentity()

    private fun selectionIdentity() = copy(diagnostic = null, workflow = workflow?.selectionIdentity())
}

internal fun IntellijActionCandidate.reviewedSource(): SourceSpan? = sourceEntry?.declaration ?: nativeEntryLocation

internal data class IntellijEvidenceChoice(
    val ref: ArtefactRef,
    val shotId: String?,
    val storyboardAction: StoryboardAction?,
    val assetRecipe: AssetRecipe?,
    val media: MediaRequest?,
    val mediaView: MediaView?,
    val nativeMedia: MediaHandoffSelection?,
    val nativeTool: MediaHandoffTool?,
    val delivery: DeliveryRequest?,
    val deliveryChannel: DeliveryChannel?,
)

internal data class IntellijWorkflowChoice(
    val pipeline: PipelineRequest?,
    val pipelineSource: PipelineSourceSelection?,
    val pipelineFormat: PipelineSourceFormat?,
    val pipelineWorkspace: WorkspaceRef?,
    val test: IntellijContextTestSelection?,
    val testResult: TestCaseResult?,
    val run: RunRef?,
    val runResults: IntellijContextRunResults?,
    val debugger: DebugSessionRef?,
    val active: IntellijActiveWorkflow?,
    val artefacts: List<ArtefactRef>,
    val logUris: List<URI>,
    val runtime: RuntimeObservation?,
    val capture: RuntimeCaptureOption?,
    val sourceReceipts: ArtefactQuery?,
    val sourcePipelines: IntellijSourcePipelineQuery?,
    val presentationWorkspace: WorkspaceRef? = null,
    val presentationBoard: aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef? = null,
) {
    fun selectionIdentity(): IntellijWorkflowChoice =
        if (run == null && active == null) {
            this
        } else {
            copy(
                runResults = null,
                active = active?.copy(progress = null),
                artefacts = emptyList(),
                logUris = emptyList(),
                runtime = null,
            )
        }
}

internal data class IntellijSourcePipelineQuery(
    val target: TargetRef,
    val source: SourceSpan,
    val cursor: String? = null,
)

internal data class IntellijContextRunResults(
    val operationId: String?,
    val phase: OperationPhase?,
    val outputs: List<ArtefactRef>,
    val logs: List<ArtefactRef>,
    val liveLogs: List<URI>,
    val sharedLogs: Boolean,
)

internal data class IntellijActiveWorkflow(
    val id: String,
    val workspace: WorkspaceRef?,
    val progress: IntellijActiveProgress?,
)

internal data class IntellijActiveProgress(
    val sequence: Long,
    val stage: String,
    val phase: OperationPhase,
    val percent: Int?,
    val outputs: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
)

internal data class IntellijProjectViewQuery(
    val workspace: WorkspaceRef,
    val target: TargetRef? = null,
    val cursor: String? = null,
    val source: SourceSpan? = null,
)

internal data class IntellijProjectViewPage<T>(
    val items: List<T>,
    val next: String?,
    val revision: String,
    val targetDiagnostics: List<IntellijProjectTargetDiagnostic>,
)

internal data class IntellijProjectTargetDiagnostic(
    val target: TargetRef,
    val diagnostics: List<Diagnostic>,
)
