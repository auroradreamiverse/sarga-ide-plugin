package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Records available evidence and the conditions required for comparison. */
data class RuntimeCapture(
    val run: RunRef,
    val artefact: ArtefactRef,
    val scene: String?,
    val frame: Long?,
    val profile: String,
    val settings: Map<String, String>,
)
