package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Preserves the original error and its authored and native references. */
data class Diagnostic(
    val code: String,
    val severity: String,
    val message: String,
    val authored: SourceSpan?,
    val native: SourceSpan?,
    val log: ArtefactRef?,
    val diagnosticId: String? = null,
    val fixIds: List<String> = emptyList(),
)
