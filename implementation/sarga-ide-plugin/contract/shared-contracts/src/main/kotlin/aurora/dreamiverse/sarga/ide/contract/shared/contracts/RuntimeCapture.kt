package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Records available evidence and the conditions required for comparison.
 *
 * @property observationRevision The approved native revision of the captured checkpoint.
 */
data class RuntimeCapture(
    val run: RunRef,
    val artefact: ArtefactRef,
    val scene: String?,
    val frame: Long?,
    val profile: String,
    val settings: Map<String, String>,
    val kind: String,
    val world: String? = null,
    val entity: String? = null,
    val observationSequence: Long? = null,
    val observationRevision: String? = null,
)
