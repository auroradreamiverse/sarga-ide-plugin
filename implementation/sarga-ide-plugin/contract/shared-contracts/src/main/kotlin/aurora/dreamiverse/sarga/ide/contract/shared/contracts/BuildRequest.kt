package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Selects the exact target and the requested validated build action. */
data class BuildRequest(
    val target: TargetRef,
    val variant: String,
    val role: String,
    val platform: String,
    val architecture: String,
    val profile: String?,
    val action: String,
    val grant: ActionGrant,
)
