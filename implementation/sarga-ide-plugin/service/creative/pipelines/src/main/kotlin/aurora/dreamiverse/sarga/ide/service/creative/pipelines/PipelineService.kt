package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelinePort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

/** Validates the approved pipeline selection before forwarding SDK requests and evidence. */
class PipelineService(
    private val sdk: SdkPipelineAccess,
) : PipelinePort {
    private val projector = PipelineProjection()

    override fun list(
        target: TargetRef,
        cursor: String?,
    ): Result<Page<PipelineEntry>> = projector.checkCatalogue(target, sdk.list(target, cursor))

    override fun discover(query: PipelineQuery): Result<Page<PipelineEntry>> {
        if (!approved(query.target, query.grant, "pipeline.discover")) return unapproved()
        val normalized = query.copy(term = query.term?.trim()?.takeIf(String::isNotBlank))
        return projector.checkCatalogue(query.target, sdk.discover(normalized))
    }

    override fun graph(request: PipelineRequest): Result<PipelineGraph> {
        if (!approved(request.target, request.grant, "pipeline.inspect")) return unapproved()
        if (!selected(request)) return wrongSelection()
        return when (val result = sdk.graph(request)) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val graph = result.value
                when {
                    graph.pipeline != request.pipeline -> {
                        wrongSelection()
                    }

                    request.graphRevision != null && request.graphRevision != graph.revision -> {
                        pipelineFailure("pipeline.graph-changed", "The graph differs from the recorded revision.")
                    }

                    else -> {
                        projector.check(graph)
                    }
                }
            }
        }
    }

    override fun run(request: PipelineRequest): Operation<PipelineRun> {
        val action = if (request.stageId == null) "pipeline.run" else "pipeline.stage"
        if (!approved(request.target, request.grant, action)) return PipelineOperation.rejected(unapproved())
        if (!selected(request) || !validRunSelection(request)) return PipelineOperation.rejected(wrongSelection())
        return PipelineOperation(sdk.run(request), request, projector)
    }

    override fun listSharedRuns(target: TargetRef) = sdk.listSharedRuns(target)

    override fun observeSharedRun(request: SharedRunSelection): Result<Operation<SharedRunRecord>> {
        val current =
            request.previousGraph?.let { previous ->
                previous.scope == request.scope &&
                    previous.runId == request.runId &&
                    previous.lastSequence == request.afterSequence
            } ?: true
        if (!current) {
            return pipelineFailure(
                "pipeline.observation-scope",
                "Resume with the graph and cursor for the selected Run UUID.",
            )
        }
        return when (val observer = sdk.observeSharedRun(request)) {
            is Result.Failure -> observer
            is Result.Success -> Result.success(SharedRunProjection(observer.value, request))
        }
    }

    override fun validateSource(source: PipelineSourceSelection): Result<List<Diagnostic>> = sdk.validateSource(source)

    override fun convertSource(
        selection: PipelineConversionSelection,
        grant: ActionGrant,
    ): Result<ArtefactRef> =
        if (selection.isApprovedBy(grant)) {
            sdk.convertSource(selection, grant)
        } else {
            unapproved()
        }

    private fun validRunSelection(request: PipelineRequest): Boolean {
        if (request.authoredPreview) return false
        val named = request.inputBindings.orEmpty()
        val selectors = listOfNotNull(request.stageId, request.profile, request.graphRevision) + named.keys
        val inputs = request.inputs + named.values
        return selectors.none(String::isBlank) && inputs.all { it.target == request.target && it.identity.isNotBlank() }
    }

    private fun selected(request: PipelineRequest): Boolean =
        request.pipeline.target == request.target && request.pipeline.identity.isNotBlank()

    private fun approved(
        target: TargetRef,
        grant: ActionGrant?,
        action: String,
    ): Boolean =
        grant != null && grant.trusted && grant.action == action && grant.workspace == target.workspace &&
            grant.selectionFingerprint.isNotBlank() && grant.selectionFingerprint == target.graphFingerprint &&
            grant.confirmation.isNotBlank()

    private fun wrongSelection() =
        pipelineFailure("pipeline.selection", "Choose the exact pipeline and inputs for this target.")

    private fun unapproved() =
        pipelineFailure("pipeline.unapproved", "Approve the pipeline action for the selected Sarga workspace.")
}
