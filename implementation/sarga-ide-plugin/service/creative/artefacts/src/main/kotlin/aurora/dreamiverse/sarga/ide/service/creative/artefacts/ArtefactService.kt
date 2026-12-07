package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkArtefactAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardReceiptAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery

/** Validates receipt query scope and the identity of the selected saved output. */
class ArtefactService(
    private val sdk: SdkArtefactAccess? = null,
    private val presentationReceipts: PresentationReceiptAccess? = null,
    private val sdkReceipts: SdkStoryboardReceiptAccess? = null,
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
        return when (val result = sdk?.browse(query.copy(cursor = raw))) {
            null -> receiptFailure("artefact.sdk-unavailable", "Select an installed Sarga SDK for these artifacts.")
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
        when (val result = sdk?.open(ref)) {
            null -> receiptFailure("artefact.sdk-unavailable", "Select an installed Sarga SDK for this artifact.")
            is Result.Failure -> result
            is Result.Success -> compatibility.interpret(result.value, ref)
        }

    override fun project(query: ArtefactProjectionQuery): Result<ArtefactView> =
        when (val result = sdk?.project(query)) {
            null -> receiptFailure("artefact.sdk-unavailable", "Select an installed Sarga SDK for this artifact.")
            is Result.Failure -> result
            is Result.Success -> compatibility.interpret(result.value, query.ref)
        }

    override fun openStoryboardReceipt(query: StoryboardReceiptQuery): Result<StoryboardReceiptOutput> {
        if (query.workspace.root != query.ref.workspace) {
            return receiptFailure("artefact.storyboard-receipt-workspace", "Open the saved receipt in its originating workspace.")
        }
        return when (query.ref.ownerKind) {
            StoryboardReceiptOwner.PRESENTATION -> openPresentationReceipt(query)
            StoryboardReceiptOwner.SDK -> openSdkReceipt(query)
        }
    }

    private fun openPresentationReceipt(query: StoryboardReceiptQuery): Result<StoryboardReceiptOutput> =
        when (val result = presentationReceipts?.openReceipt(query.workspace, query.ref)) {
            null -> receiptFailure("artefact.storyboard-owner-unavailable", "Open this export with its Presentation installation.")
            is Result.Failure -> result
            is Result.Success -> if (result.value.receipt == query.ref) {
                Result.success(StoryboardReceiptOutput.Presentation(result.value))
            } else {
                receiptFailure("artefact.storyboard-receipt-mismatch", "Presentation returned a different export receipt.")
            }
        }

    private fun openSdkReceipt(query: StoryboardReceiptQuery): Result<StoryboardReceiptOutput> {
        val target = query.target
        if (target == null || target.workspace != query.workspace) {
            return receiptFailure("artefact.storyboard-receipt-target", "Select the current SDK target for this retained output.")
        }
        return when (val result = sdkReceipts?.openStoryboardSdkReceipt(target, query.ref)) {
            null -> receiptFailure("artefact.storyboard-owner-unavailable", "Open this output with its Sarga SDK.")
            is Result.Failure -> result
            is Result.Success -> {
                val ref = result.value
                if (ref.receiptId == query.ref.receiptId && ref.identity == query.ref.digest) {
                    Result.success(StoryboardReceiptOutput.Sdk(ref.copy(storyboardReceipt = query.ref)))
                } else {
                    receiptFailure("artefact.storyboard-receipt-mismatch", "Sarga returned a different retained receipt.")
                }
            }
        }
    }

    private fun receiptFailure(code: String, message: String): Result.Failure =
        Result.Failure(listOf(artefactDiagnostic(code, message)))
}
