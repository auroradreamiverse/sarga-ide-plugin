package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies the project module and targets registered by a scaffold.
 *
 * @property moduleId The canonical Gradle module identifier.
 * @property targetIds The canonical Sarga target identifiers created in the module.
 */
data class ScaffoldRegistration(
    val moduleId: String,
    val targetIds: List<String>,
)
