package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleParent
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class ScaffoldModuleChoices(
    private val catalogue: ScaffoldCatalogue,
) {
    fun context(project: ProjectSnapshot): ScaffoldModuleContext = inspect(project).context

    fun inspect(project: ProjectSnapshot): ScaffoldModuleProject {
        val root = Path.of(project.workspace.root).toRealPath()
        val policy = scaffoldInput(root.resolve("sarga.ide.yaml"), MAX_METADATA_BYTES)
        val type = policy?.let(::readLayout)
        val declaration = scaffoldInput(root.resolve("sarga.project.json"), MAX_DECLARATION_BYTES)
        val graph = declaration?.let { moduleJson.readTree(it) }
        val candidates = catalogue.projectTypes()
        val dialect = project.dialect.id
        val shared = candidates.sharedModuleLayouts.filter { dialect in it.dialects }
        val own =
            type
                ?.takeIf { dialect in it.dialects }
                ?.moduleLayouts
                .orEmpty()
                .filter { it.registerGradleModule }
        val layouts =
            shared.associate {
                it.id to
                    catalogue.sharedLayout(it.id).moduleLayouts.single { module -> module.registerGradleModule }
            }
        val definitions = layouts + own.associateBy(ScaffoldModuleDefinition::id)
        require(definitions.size == shared.size + own.size) { "The module catalogue contains duplicate layout IDs." }
        val options =
            shared.map { ScaffoldModuleOption(it.id, it.label) } + own.map { ScaffoldModuleOption(it.id, it.label) }
        val parents = declaredParents(root, project, graph)
        val revision =
            reviewRevision(
                policy?.let(::scaffoldDigest).orEmpty(),
                declaration?.let(::scaffoldDigest).orEmpty(),
                parents.toString(),
                dialect,
            )
        val context =
            ScaffoldModuleContext(project.workspace, project.dialect, candidates.revision, revision, parents, options)
        return ScaffoldModuleProject(context, root, definitions, graph as? ObjectNode, declaration)
    }

    private fun readLayout(bytes: ByteArray): ScaffoldLayoutDefinition {
        val data = ScaffoldYaml.parse("sarga.ide.yaml", bytes)
        require(data.revision("schemaVersion") == 1) { "Unsupported IDE project settings schema." }
        data.revision("layoutRevision")
        return catalogue.resolve(data.text("projectType"), data.text("layout"))
    }

    private fun declaredParents(
        root: Path,
        project: ProjectSnapshot,
        declaration: JsonNode?,
    ): List<ScaffoldModuleParent> {
        val paths =
            declaration?.let { readDeclaration(root, it) } ?: project.declaredModules.mapValues { Path.of(it.value) }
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
        graph: JsonNode,
    ): Map<String, Path> {
        require(graph.isObject && graph.path("schemaVersion").intValue() == 1 && graph.path("projects").isArray) {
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

internal data class ScaffoldModuleProject(
    val context: ScaffoldModuleContext,
    val root: Path,
    val definitions: Map<String, ScaffoldModuleDefinition>,
    val declaration: ObjectNode?,
    val originalDeclaration: ByteArray?,
)

internal fun scaffoldInput(
    path: Path,
    limit: Long,
): ByteArray? {
    if (Files.notExists(path, NOFOLLOW_LINKS)) return null
    require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= limit) {
        "Scaffolding needs a readable local file at ${path.fileName}."
    }
    return Files.newInputStream(path).use {
        it.readNBytes(limit.toInt() + 1).also { bytes ->
            require(bytes.size <= limit) { "The file ${path.fileName} is too large to review." }
        }
    }
}

internal val moduleJson = ObjectMapper()
private const val MAX_METADATA_BYTES = 64 * 1024L
private const val MAX_DECLARATION_BYTES = 4 * 1024 * 1024L
private val MODULE_ID = Regex("(?::[A-Za-z0-9][A-Za-z0-9_-]*)+")
