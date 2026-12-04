package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * An exact build selection offered by the installed SDK for the selected target.
 *
 * @property id The native action identifier.
 * @property variant The variant to build.
 * @property roles All product roles included in the action.
 * @property platform The declared build platform.
 * @property architecture The platform ABI.
 * @property profile The declared build profile.
 * @property toolchain The selected SDK toolchain.
 * @property inputRevision The native revision of the build inputs.
 * @property stages The stages advertised for the action.
 * @property prerequisites Diagnostics to resolve before starting the action.
 * @property selectionFingerprint The approval identity for this action and target.
 * @property native Engine, toolchain revision, launch entries and required saved input slots.
 */
data class BuildAction(
    val id: String,
    val variant: String,
    val roles: List<String>,
    val platform: String,
    val architecture: String,
    val profile: String,
    val toolchain: String,
    val inputRevision: String,
    val stages: List<String>,
    val prerequisites: List<Diagnostic>,
    val selectionFingerprint: String,
    val native: NativeBuildAction? = null,
) {
    /** Checks the request fields shared with the one-shot and Gradle build routes. */
    fun matches(request: BuildRequest): Boolean =
        request.action == id && request.variant == variant && request.role == roles.firstOrNull() &&
            request.platform == platform && request.architecture == architecture && request.profile == profile
}
