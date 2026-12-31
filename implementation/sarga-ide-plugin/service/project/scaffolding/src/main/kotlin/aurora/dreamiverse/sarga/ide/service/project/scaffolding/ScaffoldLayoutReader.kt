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
        "modules",
    )
    val dialects = yaml.texts("dialects").unique("dialects") { it }
    require(dialects.isNotEmpty() && dialects.all { dialect -> SourceDialect.entries.any { it.id == dialect } }) {
        "A scaffold layout needs valid project dialects."
    }
    val fields = yaml.entries("folderFields").map(::folderField).unique("folder field IDs", ScaffoldFolderField::id)
    require(fields.all { dialects.containsAll(it.dialects) }) { "A folder field uses a syntax outside its layout." }
    val profileOptions = yaml.entries("profiles").map(::profile).unique("profiles", ScaffoldProfileOption::id)
    val folderIds = fields.mapTo(linkedSetOf(), ScaffoldFolderField::id)
    val placement = ScaffoldPlacements(folderIds, dialects, template)
    val directories = yaml.texts("directories").map { scaffoldPlacement(it, folderIds) }.unique("directories") { it }
    val moduleLayouts =
        yaml.entries("moduleLayouts").map(placement::module).unique("module layouts", ScaffoldModuleDefinition::id)
    val modules = placement.modules(yaml.entries("modules"), moduleLayouts)
    return ScaffoldLayoutDefinition(
        id = scaffoldId(yaml.text("id")),
        label = yaml.text("label"),
        revision = yaml.revision("revision"),
        dialects = dialects,
        folderFields = fields,
        profiles = profileOptions,
        directories = directories,
        files = placement.files(yaml.entries("files")),
        moduleLayouts = moduleLayouts,
        modules = modules,
    )
}

private fun folderField(yaml: ScaffoldYaml): ScaffoldFolderField {
    yaml.enforce("id", "label", "suggestedName", "dialects")
    return ScaffoldFolderField(
        scaffoldId(yaml.text("id")),
        yaml.text("label"),
        scaffoldFolder(yaml.text("suggestedName")),
        yaml.texts("dialects").unique("folder dialects") { it },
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
            "engineRoot",
            "targetKind",
            "label",
            "registerGradleModule",
            "files",
        )
        val sources = yaml.optionalText("sourceRoot")?.let(::relativeRoot)
        val resources = yaml.optionalText("resourcesRoot")?.let(::relativeRoot)
        val kind = yaml.optionalText("targetKind") ?: sources?.let { "library" }
        val register = yaml.flag("registerGradleModule")
        require(kind == null || (register && kind in supportedTargetKinds && sources != null)) {
            "A declared scaffold target requires authored sources, a supported kind and a Gradle registration."
        }
        return ScaffoldModuleDefinition(
            id = scaffoldId(yaml.text("id")),
            label = yaml.optionalText("label") ?: yaml.text("id").replace('-', ' ').replaceFirstChar(Char::uppercase),
            sourceRoot = sources,
            resourcesRoot = resources,
            measurementRoot = yaml.optionalText("measurementRoot")?.let(::relativeRoot),
            storyboardsRoot = yaml.optionalText("storyboardsRoot")?.let(::relativeRoot),
            pipelinesRoot = yaml.optionalText("pipelinesRoot")?.let(::relativeRoot),
            engineRoot = yaml.optionalText("engineRoot")?.let(::relativeRoot),
            targetKind = kind,
            registerGradleModule = register,
            files = files(yaml.entries("files")),
        )
    }

    fun modules(
        rows: List<ScaffoldYaml>,
        layouts: List<ScaffoldModuleDefinition>,
    ): List<ScaffoldModulePlacement> {
        val byLayout = layouts.associateBy(ScaffoldModuleDefinition::id)
        val modules =
            rows
                .map { yaml ->
                    yaml.enforce("id", "path", "layout", "dependsOn", "dialects")
                    val layout = yaml.text("layout")
                    require(layout in byLayout) { "Unknown module layout '$layout'." }
                    val supported = yaml.texts("dialects").unique("module dialects") { it }.ifEmpty { dialects }
                    require(dialects.containsAll(supported)) { "Scaffold module refers to an unsupported dialect." }

                    ScaffoldModulePlacement(
                        scaffoldId(yaml.text("id")),
                        relativeRoot(yaml.text("path")),
                        layout,
                        yaml.texts("dependsOn").unique("module dependency IDs") { it },
                        supported,
                    )
                }.unique(
                    "module placements",
                    ScaffoldModulePlacement::id,
                ).unique("module paths", ScaffoldModulePlacement::path)
        for (dialect in dialects) checkModuleDependencies(modules.filter { dialect in it.dialects }, byLayout)
        return modules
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

private val supportedTargetKinds = setOf("library", "test")

private fun checkModuleDependencies(
    modules: List<ScaffoldModulePlacement>,
    layouts: Map<String, ScaffoldModuleDefinition>,
) {
    val registered = modules.filter { layouts.getValue(it.layout).registerGradleModule }.map { it.id }.toSet()
    val pending = modules.associate { it.id to it.dependsOn }
    for (module in modules) {
        require(module.dependsOn.isEmpty() || (module.id in registered && registered.containsAll(module.dependsOn))) {
            "Module '${module.id}' depends on an undeclared Gradle module."
        }
    }
    val resolved = mutableSetOf<String>()
    while (resolved.size < pending.size) {
        val ready = pending.filter { (id, dependencies) -> id !in resolved && resolved.containsAll(dependencies) }
        require(ready.isNotEmpty()) { "Scaffold module dependencies contain a cycle." }
        resolved.addAll(ready.keys)
    }
}
