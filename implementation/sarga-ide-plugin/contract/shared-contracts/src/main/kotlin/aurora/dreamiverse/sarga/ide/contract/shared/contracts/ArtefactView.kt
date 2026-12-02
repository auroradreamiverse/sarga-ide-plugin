package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Returns supported structured display, contents and output provenance. */
data class ArtefactView(
    val ref: ArtefactRef,
    val metadata: Map<String, String>,
    val entries: List<ArtefactRef>,
    val members: List<SourceMatch>,
    val representation: String?,
    val reconstructed: Boolean,
    val diagnostics: List<Diagnostic>,
)
