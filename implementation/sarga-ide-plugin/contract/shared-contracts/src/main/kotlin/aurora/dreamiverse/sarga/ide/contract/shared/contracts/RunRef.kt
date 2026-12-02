package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies the actual build, destination and role of a running process. */
data class RunRef(
    val id: String,
    val build: ArtefactRef,
    val destinationId: String,
    val role: String,
    val processId: String,
)
