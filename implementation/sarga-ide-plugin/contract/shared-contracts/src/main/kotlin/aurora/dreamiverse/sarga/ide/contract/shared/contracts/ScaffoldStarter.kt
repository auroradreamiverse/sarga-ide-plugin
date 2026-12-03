package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * A starter selection advertised for the chosen kind and dialect.
 *
 * @property id The SDK starter identifier.
 * @property revision The version of the starter advertised by the SDK.
 * @property toolchainId The toolchain available for this starter.
 * @property wrapperMode The wrapper option available for the selected creation kind.
 * @property parentModuleIds Eligible parent modules for module or submodule creation.
 * @property targetIds Target selectors advertised for this creation context.
 * @property prerequisites Diagnostics to resolve before selecting the starter.
 */
data class ScaffoldStarter(
    val id: String,
    val revision: Long,
    val toolchainId: String,
    val wrapperMode: String,
    val parentModuleIds: List<String>,
    val targetIds: List<String>,
    val prerequisites: List<Diagnostic>,
)
