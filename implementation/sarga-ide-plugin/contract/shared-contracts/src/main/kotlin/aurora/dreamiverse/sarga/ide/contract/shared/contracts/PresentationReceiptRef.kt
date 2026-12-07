package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** The issuer is part of receipt identity. Only that issuer may reopen the saved data. */
enum class StoryboardReceiptOwner(val wireId: String) {
    PRESENTATION("presentation"),
    SDK("sdk"),
}

/** A durable reference that can be reopened in a fresh host for the same workspace. */
data class PresentationReceiptRef(
    val ownerKind: StoryboardReceiptOwner,
    val workspace: Uri,
    val receiptId: String,
    val digest: String,
) {
    init {
        require(workspace.scheme == "file" && !workspace.isOpaque)
        require(receiptId.isNotBlank() && isPresentationDigest(digest))
    }
}

/** A fresh view grant for a retained output. Unavailable outputs carry the owner's diagnostics. */
data class PresentationReceiptView(
    val receipt: PresentationReceiptRef,
    val viewUri: Uri?,
    val availability: String,
    val diagnostics: List<Diagnostic> = emptyList(),
) {
    init {
        viewUri?.let(::requirePresentationViewUri)
        require(availability in setOf("current", "missing", "stale"))
        require((availability == "current") == (viewUri != null))
    }
}

data class PresentationPreviewLink(
    val receipt: PresentationReceiptRef,
    val board: PresentationBoardRef,
    val entryId: String?,
)
