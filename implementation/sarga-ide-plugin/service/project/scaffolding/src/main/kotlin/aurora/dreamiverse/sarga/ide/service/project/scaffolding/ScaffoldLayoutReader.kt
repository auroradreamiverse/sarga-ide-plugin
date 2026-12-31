package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldFolderField
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProfileOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect

internal fun readLayout(
    yaml: ScaffoldYaml,
    template: (String) -> String,
): ScaffoldLayoutDefinition {
    yaml.enforce(
        "id",
        "label",
        "revision",
        "dialects",
        "folderFields",
        "profiles",
        "directories",
        "files",
        "moduleLayouts",
    )
    val dialects = yaml.texts("dialects").unique("dialects") { it }
    require(dialects.isNotEmpty() && dialects.all { dialect -> SourceDialect.entries.any { it.id == dialect } }) {
        "A scaffold layout needs valid project dialects."
    }
    val fields = yaml.entries("folderFields").map(::folderField).unique("folder field IDs", ScaffoldFolderField::id)
    val profileOptions = yaml.entries("profiles").map(::profile).unique("profiles", ScaffoldProfileOption::id)
    val folderIds = fields.mapTo(linkedSetOf(), ScaffoldFolderField::id)
    val placement = ScaffoldPlacements(folderIds, dialects, template)
    val directories = yaml.texts("directories").map { scaffoldPlacement(it, folderIds) }.unique("directories") { it }
    return ScaffoldLayoutDefinition(
        id = scaffoldId(yaml.text("id")),
        label = yaml.text("label"),
        revision = yaml.revision("revision"),
        dialects = dialects,
        folderFields = fields,
        profiles = profileOptions,
        directories = directories,
        files = placement.files(yaml.entries("files")),
        moduleLayouts =
            yaml
                .entries(
                    "moduleLayouts",
                ).map(placement::module)
                .unique("module layouts", ScaffoldModuleDefinition::id),
    )
}

private fun folderField(yaml: ScaffoldYaml): ScaffoldFolderField {
    yaml.enforce("id", "label", "suggestedName")
    return ScaffoldFolderField(
        scaffoldId(yaml.text("id")),
        yaml.text("label"),
        scaffoldFolder(yaml.text("suggestedName")),
    )
}

private fun profile(yaml: ScaffoldYaml): ScaffoldProfileOption {
    yaml.enforce("id", "label", "revision")
    return ScaffoldProfileOption(scaffoldId(yaml.text("id")), yaml.text("label"), yaml.revision("revision"))
}

private class ScaffoldPlacements(
    private val folderIds: Set<String>,
    private val dialects: List<String>,
    private val template: (String) -> String,
) {
    fun module(yaml: ScaffoldYaml): ScaffoldModuleDefinition {
        yaml.enforce(
            "id",
            "sourceRoot",
            "resourcesRoot",
            "measurementRoot",
            "storyboardsRoot",
            "pipelinesRoot",
            "registerGradleModule",
            "files",
        )
        val sources = yaml.optionalText("sourceRoot")?.let(::relativeRoot)
        val resources = yaml.optionalText("resourcesRoot")?.let(::relativeRoot)
        val register = yaml.flag("registerGradleModule")
        require(
            sources == null || register,
        ) { "A scaffold module with authored sources requires a Gradle registration." }
        return ScaffoldModuleDefinition(
            id = scaffoldId(yaml.text("id")),
            sourceRoot = sources,
            resourcesRoot = resources,
            measurementRoot = yaml.optionalText("measurementRoot")?.let(::relativeRoot),
            storyboardsRoot = yaml.optionalText("storyboardsRoot")?.let(::relativeRoot),
            pipelinesRoot = yaml.optionalText("pipelinesRoot")?.let(::relativeRoot),
            registerGradleModule = register,
            files = files(yaml.entries("files")),
        )
    }

    fun files(rows: List<ScaffoldYaml>): List<ScaffoldFilePlacement> {
        val files =
            rows.map { yaml ->
                yaml.enforce("path", "template", "dialect")
                val dialect = yaml.optionalText("dialect")
                require(dialect == null || dialect in dialects) { "A scaffold file has an unsupported dialect." }
                ScaffoldFilePlacement(relativeRoot(yaml.text("path")), template(yaml.text("template")), dialect)
            }
        for (dialect in dialects) {
            files
                .filter {
                    it.dialect == null || it.dialect == dialect
                }.unique("file outputs for $dialect", ScaffoldFilePlacement::path)
        }
        return files
    }

    private fun relativeRoot(path: String): String = scaffoldPlacement(path, folderIds)
}
