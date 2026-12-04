package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment

/** Source-bound render and native application review on the shared LSP connection. */
@JsonSegment("sarga")
internal class SargaMediaReviewRequests(
    private val clients: SargaClientComposition,
    private val workspaces: SargaWorkspaceService,
    private val operations: WorkflowOperations,
) {
    @JsonRequest("media/renderOptions")
    fun renderOptions(request: MediaRequest) =
        operations.read { creative(request.target) { it.renderOptions(request) } }

    @JsonRequest("media/handoffPlan")
    fun mediaHandoff(request: MediaHandoffSelection) =
        operations.read {
            creative(request.source.target) { it.mediaHandoff(request) }
        }

    @JsonRequest("media/handoffOpen")
    fun openMedia(request: ReviewedMediaHandoff) =
        operations.read {
            creative(request.plan.selection.source.target) { it.openMedia(request) }
        }

    private inline fun <T> creative(
        ref: TargetRef?,
        crossinline work: (CreativeClientApi) -> Result<T>,
    ): Result<T> {
        if (ref == null) return workspaceFailure("workspace.target", "Choose a project target for this selection.")
        return when (val current = workspaces.requireTarget(ref)) {
            is Result.Failure -> current
            is Result.Success -> clients.useClients(current.value.ref) { work(it.creative) }
        }
    }
}
