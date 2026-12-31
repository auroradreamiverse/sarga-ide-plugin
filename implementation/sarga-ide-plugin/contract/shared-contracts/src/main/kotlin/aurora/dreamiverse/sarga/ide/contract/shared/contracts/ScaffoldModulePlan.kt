package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * The module inputs reviewed against a single selected project.
 * @property workspace The project revision selected in the editor.
 * @property catalogueRevision Packaged module options shown to the user.
 * @property declarationRevision The declared parent and layout inputs shown to the user.
 * @property parent Exact Gradle parent and directory shown in the parent picker.
 * @property layoutId Selected local module layout.
 * @property name Name of the new module.
 */
data class ScaffoldModuleSelection(
    val workspace: WorkspaceRef,
    val catalogueRevision: String,
    val declarationRevision: String,
    val parent: ScaffoldModuleParent,
    val layoutId: String,
    val name: String,
)

/**
 * Approval of an exact local module preview.
 * @property selection Inputs reviewed in the editor.
 * @property revision Fingerprint returned for those inputs and the reviewed edits.
 */
data class ScaffoldModuleApproval(
    val selection: ScaffoldModuleSelection,
    val revision: String,
)

/**
 * The read-only module preview shown by the editor.
 * @property selection Inputs approved for the exact workspace and layout.
 * @property module Planned Gradle module and optional Sarga target.
 * @property destination Absolute directory of the new module.
 * @property directories Directories to create, relative to the project root.
 * @property files Exact intended file changes relative to the owning project.
 * @property revision Preview fingerprint for later approval.
 */
data class ScaffoldModulePlan(
    val selection: ScaffoldModuleSelection,
    val module: ScaffoldModuleReview,
    val destination: Uri,
    val directories: List<String>,
    val files: List<ScaffoldModuleFile>,
    val revision: String,
)

/**
 * A file in the exact module preview.
 * @property relativePath Path relative to the owning project.
 * @property before Digest for an update, or null for a new file.
 * @property after Digest of the bytes the planner produced.
 */
data class ScaffoldModuleFile(
    val relativePath: String,
    val before: FileHash?,
    val after: FileHash,
)
