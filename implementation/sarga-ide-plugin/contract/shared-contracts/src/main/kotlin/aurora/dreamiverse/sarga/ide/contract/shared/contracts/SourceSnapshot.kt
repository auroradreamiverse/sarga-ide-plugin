package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Carries the exact unsaved or saved source text used for analysis. */
data class SourceSnapshot(
    val target: TargetRef,
    val uri: Uri,
    val version: Long,
    val text: String,
)
