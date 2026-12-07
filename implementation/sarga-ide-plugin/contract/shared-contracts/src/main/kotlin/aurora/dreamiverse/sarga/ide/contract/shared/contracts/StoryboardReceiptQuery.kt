package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reopen a durable receipt using the selected workspace and, for native output, its SDK target. */
data class StoryboardReceiptQuery(
    val workspace: WorkspaceRef,
    val ref: PresentationReceiptRef,
    val target: TargetRef? = null,
)

sealed interface StoryboardReceiptOutput {
    data class Presentation(val view: PresentationReceiptView) : StoryboardReceiptOutput
    data class Sdk(val artefact: ArtefactRef) : StoryboardReceiptOutput
}

fun interface PresentationReceiptAccess {
    fun openReceipt(workspace: WorkspaceRef, ref: PresentationReceiptRef): Result<PresentationReceiptView>
}

fun interface SdkStoryboardReceiptAccess {
    fun openStoryboardSdkReceipt(target: TargetRef, ref: PresentationReceiptRef): Result<ArtefactRef>
}
