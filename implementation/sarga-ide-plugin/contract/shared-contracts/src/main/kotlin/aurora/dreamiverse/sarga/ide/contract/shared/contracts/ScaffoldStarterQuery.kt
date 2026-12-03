package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects a workspace and destination context for the installed SDK starter catalogue.
 *
 * @property workspace The current editor workspace revision.
 * @property parent The selected directory inside the workspace.
 * @property kind The requested project, module, or submodule creation.
 * @property sdk The selected installed SDK.
 * @property dialect The project's source syntax.
 * @property targetIds Optional SDK target selectors that filter discovery.
 */
data class ScaffoldStarterQuery(
    val workspace: WorkspaceRef,
    val parent: Uri,
    val kind: String,
    val sdk: String,
    val dialect: SourceDialect,
    val targetIds: List<String>? = null,
)
