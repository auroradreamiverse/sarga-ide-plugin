package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * The launch selections owned by a published SDK build receipt.
 *
 * @property entries The available entry identifiers.
 * @property roles The roles this artefact can launch.
 * @property variant The variant captured by the build.
 * @property profile The producing build profile.
 */
data class LaunchArtefact(
    val entries: List<String>,
    val roles: List<String>,
    val variant: String,
    val profile: String,
)
