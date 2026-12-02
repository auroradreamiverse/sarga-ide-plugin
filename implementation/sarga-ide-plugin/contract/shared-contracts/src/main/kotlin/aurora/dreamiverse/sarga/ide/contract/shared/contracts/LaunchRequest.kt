package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Selects the target, optional exact build and requested runtime roles. */
data class LaunchRequest(
    val target: TargetRef,
    val build: ArtefactRef?,
    val destinationId: String,
    val variant: String,
    val entry: String?,
    val map: String?,
    val arguments: List<String>,
    val roles: List<String>,
    val debug: Boolean,
    val grant: ActionGrant,
)
