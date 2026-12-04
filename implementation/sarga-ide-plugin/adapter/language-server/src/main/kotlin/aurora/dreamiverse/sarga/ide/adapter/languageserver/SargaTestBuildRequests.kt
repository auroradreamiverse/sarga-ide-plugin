package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment

/** Queries native test options for the current IDE target and selected saved build. */
@JsonSegment("sarga")
internal class SargaTestBuildRequests(
    private val clients: SargaClientComposition,
    private val workspaces: SargaWorkspaceService,
    private val operations: WorkflowOperations,
) {
    @JsonRequest("tests/discoverBuild")
    fun discoverBuild(request: TestBuildSelection) =
        operations.read {
            when (val current = workspaces.requireTarget(request.target)) {
                is Result.Failure -> current
                is Result.Success -> clients.useClients(current.value.ref) { it.verification.discoverBuild(request) }
            }
        }

    @JsonRequest("tests/retained")
    fun retainedTests(matrix: ArtefactRef) =
        operations.read {
            val target =
                matrix.target
                    ?: return@read workspaceFailure(
                        "workspace.target",
                        "Choose the original target of the retained test matrix.",
                    )
            when (val current = workspaces.requireTarget(target)) {
                is Result.Failure -> current
                is Result.Success -> clients.useClients(current.value.ref) { it.verification.retainedTests(matrix) }
            }
        }
}
