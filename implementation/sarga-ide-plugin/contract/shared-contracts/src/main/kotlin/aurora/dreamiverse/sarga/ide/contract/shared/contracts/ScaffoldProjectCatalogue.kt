package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Project creation choices read from the IDE plugin's packaged catalogue.
 * @property revision Digest of the catalogue and its referenced layout and template resources.
 * @property projectTypes Project types in their declared display order.
 * @property sharedModuleLayouts Layouts available to projects created before IDE metadata.
 */
data class ScaffoldProjectCatalogue(
    val revision: String,
    val projectTypes: List<ScaffoldProjectType>,
    val sharedModuleLayouts: List<ScaffoldLayoutOption>,
)

/**
 * A configurable type offered by both editor adapters.
 * @property id Stable identity used in project metadata and review.
 * @property label Display text supplied by the catalogue.
 * @property layouts The layouts offered for this project type.
 */
data class ScaffoldProjectType(
    val id: String,
    val label: String,
    val layouts: List<ScaffoldLayoutOption>,
)

/**
 * The inputs an editor can offer for a catalogue layout.
 * @property id Stable layout identity.
 * @property label Layout display name.
 * @property revision Revision of the selected layout.
 * @property dialects Supported authoring syntax IDs.
 * @property folderFields Folder names selected by the user.
 * @property profiles Available tool or project presets for this layout.
 */
data class ScaffoldLayoutOption(
    val id: String,
    val label: String,
    val revision: Int,
    val dialects: List<String>,
    val folderFields: List<ScaffoldFolderField>,
    val profiles: List<ScaffoldProfileOption>,
)

/**
 * A user-named directory required by a layout.
 * @property id Stable reference for a file or directory placement rule.
 * @property label The label shown in the project form.
 * @property suggestedName Starter value the user can change.
 * @property dialects Syntax IDs that use this folder, empty when all dialects use it.
 */
data class ScaffoldFolderField(
    val id: String,
    val label: String,
    val suggestedName: String,
    val dialects: List<String> = emptyList(),
)

/**
 * A profile offered for a layout.
 * @property id Stable profile identity.
 * @property label Display name.
 * @property revision Revision of the profile bound to the review.
 */
data class ScaffoldProfileOption(
    val id: String,
    val label: String,
    val revision: Int,
)
