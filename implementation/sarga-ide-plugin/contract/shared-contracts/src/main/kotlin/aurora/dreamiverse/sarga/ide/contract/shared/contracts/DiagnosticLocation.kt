package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** The source file and coordinates reported by a native provider. */
data class DiagnosticLocation(
    /** Source path as reported by the provider. */
    val file: String,
    /** Optional provider line coordinate. */
    val line: Int?,
    /** Optional provider column coordinate. */
    val column: Int?,
)
