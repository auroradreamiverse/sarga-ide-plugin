package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkArtefactAccess

/** Validates receipt query scope and the identity of the selected saved output. */
class ArtefactService(
    private val sdk: SdkArtefactAccess,
) : ArtefactPort {
    private val compatibility = ArtefactFormatResolver()

    override fun browse(query: ArtefactQuery): Result<Page<ArtefactView>> =
        when (val result = sdk.browse(query)) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val page = result.value
                if (page.revision.isBlank() || page.items.any { !matches(query, it) }) {
                    Result.failure(
                        listOf(
                            artefactDiagnostic(
                                "artefact.scope",
                                "The returned outputs do not match the selected target and filters.",
                            ),
                        ),
                    )
                } else {
                    Result.success(page.copy(items = page.items.map(compatibility::summary)))
                }
            }
        }

    override fun open(ref: ArtefactRef): Result<ArtefactView> =
        when (val result = sdk.open(ref)) {
            is Result.Failure -> result
            is Result.Success -> compatibility.interpret(result.value, ref)
        }

    private fun matches(
        query: ArtefactQuery,
        view: ArtefactView,
    ): Boolean {
        val ref = view.ref
        val expected =
            mapOf(
                "operationId" to query.operationId,
                "producerId" to query.producerId,
                "stageId" to query.stageId,
                "variantId" to query.variantId,
                "toolchainId" to query.toolchainId,
            )
        return query.target == ref.target &&
            (query.format == null || query.format == ref.format) &&
            (query.producer == null || query.producer == ref.producer || query.producer == ref.nativeOperationId) &&
            expected.all { (key, value) -> value == null || view.metadata[key] == value }
    }
}
