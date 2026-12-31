package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldFolderField
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldLayoutOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProfileOption

internal data class ScaffoldLayoutDefinition(
    val id: String,
    val label: String,
    val revision: Int,
    val dialects: List<String>,
    val folderFields: List<ScaffoldFolderField>,
    val profiles: List<ScaffoldProfileOption>,
    val directories: List<String>,
    val files: List<ScaffoldFilePlacement>,
    val moduleLayouts: List<ScaffoldModuleDefinition>,
    val modules: List<ScaffoldModulePlacement>,
) {
    fun modulesFor(dialect: String): List<ScaffoldModulePlacement> {
        require(dialect in dialects) { "Layout '$id' does not support '$dialect' syntax." }
        return modules.filter { dialect in it.dialects }
    }

    fun option(label: String = this.label) = ScaffoldLayoutOption(id, label, revision, dialects, folderFields, profiles)
}

internal data class ScaffoldFilePlacement(
    val path: String,
    val template: String,
    val dialect: String?,
)

internal data class ScaffoldModulePlacement(
    val id: String,
    val path: String,
    val layout: String,
    val dependsOn: List<String>,
    val dialects: List<String>,
)

internal data class ScaffoldModuleDefinition(
    val id: String,
    val label: String,
    val sourceRoot: String?,
    val resourcesRoot: String?,
    val measurementRoot: String?,
    val storyboardsRoot: String?,
    val pipelinesRoot: String?,
    val engineRoot: String?,
    val targetKind: String?,
    val registerGradleModule: Boolean,
    val files: List<ScaffoldFilePlacement>,
)
