package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleParent
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class ScaffoldModuleChoices(
    private val catalogue: ScaffoldCatalogue,
) {
    fun context(project: ProjectSnapshot): ScaffoldModuleContext {
        val root = Path.of(project.workspace.root).toRealPath()
        val policy = root.resolve("sarga.ide.yaml")
        val own = readLayout(policy)
        val type = own?.let { catalogue.resolve(it.first, it.second) }
        val candidates = catalogue.projectTypes()
        val dialect = project.dialect.id
        val shared = candidates.sharedModuleLayouts.filter { dialect in it.dialects }
        val sharedOptions = shared.map { ScaffoldModuleOption(it.id, it.label) }
        val ownOptions =
            type
                ?.moduleLayouts
                .orEmpty()
                .filter { it.registerGradleModule && type != null && dialect in type.dialects }
                .map { definition -> ScaffoldModuleOption(definition.id, definition.label) }
        val parents = declaredParents(root, project)
        val options = sharedOptions + ownOptions
        require(options.distinctBy(ScaffoldModuleOption::id).size == options.size) {
            "The module catalogue contains duplicate layout IDs."
        }
        return ScaffoldModuleContext(project.workspace, project.dialect, candidates.revision, parents, options)
    }

    private fun readLayout(path: Path): Pair<String, String>? {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= MAX_METADATA_BYTES) {
            "The IDE project settings must be a local YAML file."
        }
        val data = ScaffoldYaml.parse(path.fileName.toString(), Files.readAllBytes(path))
        require(data.revision("schemaVersion") == 1) { "Unsupported IDE project settings schema." }
        data.revision("layoutRevision")
        return data.text("projectType") to data.text("layout")
    }

    private fun declaredParents(
        root: Path,
        project: ProjectSnapshot,
    ): List<ScaffoldModuleParent> {
        val file = root.resolve("sarga.project.json")
        val paths =
            if (Files.notExists(file, NOFOLLOW_LINKS)) {
                project.declaredModules.mapValues { Path.of(it.value) }
            } else {
                readDeclaration(root, file)
            }
        val candidates = paths + (":" to root)
        return candidates.toSortedMap().map { (id, path) ->
            require(id == ":" || MODULE_ID.matches(id)) { "Invalid declared Gradle module ID: '$id'." }
            require(
                path == path.normalize() && path.startsWith(root) && Files.isDirectory(path, NOFOLLOW_LINKS) &&
                    path == path.toRealPath(),
            ) {
                "Declared module '$id' must use an existing local directory in the project."
            }
            ScaffoldModuleParent(id, path.toUri())
        }
    }

    private fun readDeclaration(
        root: Path,
        file: Path,
    ): Map<String, Path> {
        require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) <= MAX_DECLARATION_BYTES) {
            "The Sarga project declaration must be a local JSON file."
        }
        val graph = Files.newInputStream(file).use { ObjectMapper().readTree(it) }
        require(graph?.path("schemaVersion")?.intValue() == 1 && graph.path("projects").isArray) {
            "Unsupported Sarga project declaration schema."
        }
        val modules = graph.path("projects")
        val paths =
            buildMap {
                for (record in modules) {
                    val id =
                        checkNotNull(record.path("projectPath").textValue()) { "A declared project has no Gradle ID." }
                    val path =
                        Path.of(
                            checkNotNull(
                                record.path("directory").textValue(),
                            ) { "A declared project has no directory." },
                        )
                    require(
                        !path.isAbsolute && path == path.normalize(),
                    ) { "Invalid directory for declared module '$id'." }
                    require(put(id, root.resolve(path)) == null) { "Gradle module '$id' is declared twice." }
                }
            }
        require(paths[":"] == root) { "The declared Gradle root must own the selected project." }
        return paths
    }
}

private const val MAX_METADATA_BYTES = 64 * 1024L
private const val MAX_DECLARATION_BYTES = 4 * 1024 * 1024L
private val MODULE_ID = Regex("(?::[A-Za-z0-9][A-Za-z0-9_-]*)+")
