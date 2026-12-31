package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * The exact project inputs sent from either editor for a read-only review.
 * @property catalogueRevision Bundled resource revision from the form.
 * @property typeId Selected project type identity.
 * @property layoutId Selected layout identity within the project type.
 * @property projectName User-selected project name and destination directory name.
 * @property location Local parent directory of the new project.
 * @property dialect Project-wide syntax ID.
 * @property folderNames Values for the selected layout's folder fields.
 * @property profileId Selected profile when the layout requires one.
 */
data class ScaffoldProjectSelection(
    val catalogueRevision: String,
    val typeId: String,
    val layoutId: String,
    val projectName: String,
    val location: Uri,
    val dialect: String,
    val folderNames: Map<String, String>,
    val profileId: String? = null,
)

/**
 * The proposed layout shown before files are written.
 * @property selection Validated inputs displayed in the editor.
 * @property destination Exact canonical project destination.
 * @property directories Directories to create, relative to the project.
 * @property files Files to write, relative to the project.
 * @property modules Gradle module and Sarga target registrations.
 * @property revision Identity of the reviewed selection and path inventory.
 */
data class ScaffoldProjectReview(
    val selection: ScaffoldProjectSelection,
    val destination: Uri,
    val directories: List<String>,
    val files: List<String>,
    val modules: List<ScaffoldModuleReview>,
    val revision: String,
)

/**
 * A module registration in the proposed project.
 * @property id Exact Gradle project path.
 * @property directory Exact project-relative path.
 * @property targetId Exact Sarga target selector when the module publishes one.
 * @property targetKind Declared target kind, when applicable.
 * @property dependencies Gradle module IDs used by the target.
 */
data class ScaffoldModuleReview(
    val id: String,
    val directory: String,
    val targetId: String?,
    val targetKind: String?,
    val dependencies: List<String>,
)

/**
 * The exact local plan explicitly approved by the editor.
 * @property selection The selection contained in the review.
 * @property revision The plan revision returned by the shared scaffolding service.
 */
data class ScaffoldProjectApproval(
    val selection: ScaffoldProjectSelection,
    val revision: String,
)
