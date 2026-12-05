package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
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

    override fun browse(query: ArtefactQuery): Result<Page<ArtefactView>> {
        val cursor = SourceReceiptCursor(query)
        val raw = query.cursor?.let(cursor::unwrap)
        if (query.cursor != null && raw == null) {
            return Result.failure(
                listOf(artefactDiagnostic("artefact.source-cursor", "The receipt source selection changed.")),
            )
        }
        return when (val result = sdk.browse(query.copy(cursor = raw))) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val page = result.value
                compatibility.reviewPage(query, page.copy(next = page.next?.let(cursor::wrap)))
            }
        }
    }

    override fun open(ref: ArtefactRef): Result<ArtefactView> =
        when (val result = sdk.open(ref)) {
            is Result.Failure -> result
            is Result.Success -> compatibility.interpret(result.value, ref)
        }

    override fun project(query: ArtefactProjectionQuery): Result<ArtefactView> =
        when (val result = sdk.project(query)) {
            is Result.Failure -> result
            is Result.Success -> compatibility.interpret(result.value, query.ref)
        }
}
