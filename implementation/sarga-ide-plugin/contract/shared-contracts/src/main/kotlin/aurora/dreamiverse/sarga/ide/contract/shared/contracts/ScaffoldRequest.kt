package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Carries the chosen parent, starter, capabilities and project target plan.
 *
 * @property selectedStarter The exact native starter offered by the installed SDK, when selected.
 */
data class ScaffoldRequest(
    val workspace: WorkspaceRef,
    val parent: Uri,
    val name: String,
    val kind: String,
    val sdk: String,
    val dialect: SourceDialect,
    val starter: String?,
    val modules: List<String>,
    val capabilities: Set<String>,
    val targets: List<String>,
    val wrapper: Boolean,
    val parentModule: String? = null,
    val selectedStarter: ScaffoldStarter? = null,
    /** Exact advertised native project selection presented for review. */
    val gameSelection: GameStarterSelection? = null,
)
