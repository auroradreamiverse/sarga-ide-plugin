package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Retains the exact CLI selector and the observed registration revision. */
data class PipelineEntry(
    val id: String,
    val name: String,
    val version: Int,
    val origin: String,
    val runnable: Boolean,
    val ref: ArtefactRef?,
    val revision: String,
)
