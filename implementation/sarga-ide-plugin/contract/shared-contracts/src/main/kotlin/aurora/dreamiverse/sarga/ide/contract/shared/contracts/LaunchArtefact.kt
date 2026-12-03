package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * The launch selections owned by a published SDK build receipt.
 *
 * @property entries The available entry identifiers.
 * @property roles The roles this artefact can launch.
 * @property variant The variant captured by the build.
 * @property profile The producing build profile.
 * @property buildFingerprint SDK revision of the launchable build inputs.
 * @property platform The platform selected when the launchable build was produced.
 * @property architecture The launchable build's platform ABI.
 * @property destinationKinds SDK destination classes that accept the launchable output.
 */
data class LaunchArtefact(
    val entries: List<String>,
    val roles: List<String>,
    val variant: String,
    val profile: String,
    val buildFingerprint: String? = null,
    val platform: String? = null,
    val architecture: String? = null,
    val destinationKinds: List<String> = emptyList(),
)
