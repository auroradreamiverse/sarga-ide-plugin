package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Module creation choices for one discovered project.
 * @property workspace The current editor project which owns the module.
 * @property dialect Syntax inherited by every new module in this project.
 * @property catalogueRevision Bundled starter catalogue revision.
 * @property declarationRevision Fingerprint of the metadata and declarations read for these choices.
 * @property parents The root and declared parent modules.
 * @property layouts Eligible plugin-owned module layouts.
 */
data class ScaffoldModuleContext(
    val workspace: WorkspaceRef,
    val dialect: SourceDialect,
    val catalogueRevision: String,
    val declarationRevision: String,
    val parents: List<ScaffoldModuleParent>,
    val layouts: List<ScaffoldModuleOption>,
)

/**
 * A declared Gradle module which may own the added module.
 * @property id Exact Gradle project path, including ":" for the project root.
 * @property directory Canonical directory for this project or module.
 */
data class ScaffoldModuleParent(
    val id: String,
    val directory: Uri,
)

/**
 * A registered module layout offered to this workspace.
 * @property id Exact layout selector within the current project.
 * @property label Display label shared by both editors.
 */
data class ScaffoldModuleOption(
    val id: String,
    val label: String,
)
