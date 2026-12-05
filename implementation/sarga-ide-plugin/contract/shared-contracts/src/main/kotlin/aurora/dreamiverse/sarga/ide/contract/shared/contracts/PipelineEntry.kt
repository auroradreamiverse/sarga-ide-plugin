package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Retains the exact CLI selector and the observed registration revision.
 *
 * @property version The version reported for a project pipeline or packaged library definition.
 */
data class PipelineEntry(
    val id: String,
    val name: String,
    val version: String,
    val origin: String,
    val runnable: Boolean,
    val ref: ArtefactRef?,
    val revision: String,
)
