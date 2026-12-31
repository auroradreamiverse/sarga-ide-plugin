package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Carries ordered stage changes and terminal results, with partial outputs where available.
 * @property detail Status text reported by the selected operation, when available.
 */
data class OperationEvent<T>(
    val operationId: String,
    val sequence: Long,
    val stage: String,
    val phase: OperationPhase,
    val progress: Int?,
    val outputs: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
    val terminal: Result<T>?,
    val snapshot: T? = null,
    val elapsed: Duration? = null,
    val detail: String? = null,
)
