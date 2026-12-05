package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Returns supported structured display, contents and output provenance.
 *
 * @property sources Source URIs attested by the SDK receipt.
 * @property dependencyReceiptIds The exact input or predecessor receipts reported by the SDK.
 * @property projection The SDK's verified structured view of the selected receipt.
 */
data class ArtefactView(
    val ref: ArtefactRef,
    val metadata: Map<String, String>,
    val entries: List<ArtefactRef>,
    val members: List<SourceMatch>,
    val representation: String?,
    val reconstructed: Boolean,
    val diagnostics: List<Diagnostic>,
    val sources: List<Uri> = emptyList(),
    val dependencyReceiptIds: List<String> = emptyList(),
    val projection: ArtefactProjection? = null,
)
