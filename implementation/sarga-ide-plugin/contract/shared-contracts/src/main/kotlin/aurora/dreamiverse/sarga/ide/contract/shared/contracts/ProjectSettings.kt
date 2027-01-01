package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Displays an effective value with its reported owner.
 * @property label Display name of the setting.
 * @property values Reported values in display order, or empty when unavailable.
 * @property source Declaration or tool that supplied the value.
 */
data class ProjectSetting(
    val label: String,
    val values: List<String>,
    val source: String,
)

/**
 * A declared module, target, execution or pipeline and its read-only inventory.
 * @property id Exact ID of the record within its page.
 * @property label Display name for the selector.
 * @property fields Effective values for this declaration.
 */
data class ProjectSettingsRecord(
    val id: String,
    val label: String,
    val fields: List<ProjectSetting>,
)

/**
 * Settings for one category in the active project.
 * @property title Category name shown in the editor.
 * @property records Declarations available in this category.
 * @property reason Provider explanation when some data is unavailable.
 */
data class ProjectSettingsPage(
    val title: String,
    val records: List<ProjectSettingsRecord>,
    val reason: String? = null,
)

/**
 * Settings returned for an exact workspace revision.
 * @property workspace Project whose declarations provided the settings.
 * @property pages Ordered settings categories for the project.
 * @property toolVersions Effective project tool declaration when available.
 */
data class ProjectSettings(
    val workspace: WorkspaceRef,
    val pages: List<ProjectSettingsPage>,
    val toolVersions: ProjectToolVersions? = null,
)
