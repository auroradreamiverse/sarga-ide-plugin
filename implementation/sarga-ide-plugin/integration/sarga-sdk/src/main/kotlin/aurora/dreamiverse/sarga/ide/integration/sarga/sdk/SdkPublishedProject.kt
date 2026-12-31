package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Enumerates the published registrations before asking Sarga for facts about each selection. */
internal class SdkPublishedProject private constructor(
    val root: Path,
    private val declarations: Map<Path, String?>,
    val targets: List<SdkPublishedTarget>,
    val modules: Map<String, Path>,
) {
    val graphRevision: String get() = checkNotNull(declarations[SdkBuildScope.declarationsFile(root)])

    fun fingerprint(
        sdk: String,
        sdkRevision: String,
        targetId: String? = null,
    ): String =
        sha256(
            (
                listOf(sdk, sdkRevision, targetId.orEmpty()) +
                    declarations.map { (file, digest) ->
                        "${file.fileName}=${digest.orEmpty()}"
                    }
            ).joinToString("\u0000").toByteArray(),
        )

    fun runDeclarations(): JsonNode? {
        val file = root.resolve("sarga.run.json")
        val bytes = read(file) ?: return null
        require(sha256(bytes) == declarations[file]) { "Sarga changed its run declarations during discovery." }
        return sdkIdeJson.readTree(bytes)
    }

    fun isCurrent(): Boolean = declarations.all { (file, digest) -> read(file)?.let(::sha256) == digest }

    companion object {
        fun open(root: Path): SdkPublishedProject? {
            val projectFile = SdkBuildScope.declarationsFile(root)
            val project = read(projectFile) ?: return null
            val graph = sdkIdeJson.readTree(project)
            require(graph != null && graph.path("schemaVersion").isInt && graph.path("schemaVersion").intValue() == 1) {
                "Unsupported Sarga project declaration schema."
            }
            val modules = modules(root, graph)
            val targets = graph.items("targets").map { row -> target(row, modules) }
            require(targets.map { it.id }.toSet().size == targets.size) { "Sarga published duplicate target IDs." }

            val declarations = linkedMapOf<Path, String?>(projectFile to sha256(project))
            for (file in listOf("sarga.build.json", "sarga.run.json").map(root::resolve)) {
                declarations[file] =
                    read(file)?.let { bytes ->
                        val json = sdkIdeJson.readTree(bytes)
                        require(
                            json != null && json.isObject,
                        ) { "Sarga published an invalid ${file.fileName} declaration." }
                        sha256(bytes)
                    }
            }
            return SdkPublishedProject(root, declarations, targets, modules)
        }

        private fun modules(
            root: Path,
            graph: JsonNode,
        ): Map<String, Path> =
            buildMap {
                for (row in graph.items("projects")) {
                    val module = sdkIdeText(row, "projectPath")
                    val relative =
                        requireNotNull(row.path("directory").textValue()) { "Sarga omitted a project directory." }
                    val directory = root.resolve(relative).normalize()
                    require(
                        !Path.of(relative).isAbsolute && directory.startsWith(root) &&
                            directory == directory.toRealPath(),
                    ) {
                        "Sarga published a project directory outside its canonical workspace: $relative."
                    }
                    require(put(module, directory) == null) { "Sarga published duplicate module $module." }
                }
                require(get(":") == root) { "Sarga project declarations must select their own root directory." }
            }

        private fun target(
            row: JsonNode,
            modules: Map<String, Path>,
        ): SdkPublishedTarget {
            val id = sdkIdeText(row, "id")
            val name = id.substringAfterLast(':')
            val module = id.substringBeforeLast(':').ifEmpty { ":" }
            require(id.startsWith(':') && name.isNotBlank()) { "Invalid Sarga target ID: $id." }
            val directory = requireNotNull(modules[module]) { "Sarga target $id has no published module." }
            val resourceOnly =
                row.get("resourceOnly")?.let {
                    require(it.isBoolean) { "Sarga published an invalid resourceOnly value for $id." }
                    it.booleanValue()
                } ?: false
            return SdkPublishedTarget(id, module, name, directory, resourceOnly)
        }

        private fun read(file: Path): ByteArray? {
            if (Files.notExists(file, NOFOLLOW_LINKS)) return null
            require(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Sarga declaration must be a regular file: $file." }
            return Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(SDK_DECLARATION_LIMIT + 1) }.also {
                require(it.size <= SDK_DECLARATION_LIMIT) { "Sarga declaration exceeds the SDK document limit: $file." }
            }
        }

        private fun sha256(bytes: ByteArray): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private const val SDK_DECLARATION_LIMIT = 4 * 1024 * 1024
    }
}

internal data class SdkPublishedTarget(
    val id: String,
    val module: String,
    val name: String,
    val directory: Path,
    val resourceOnly: Boolean,
)

internal fun publishedRunSelector(record: JsonNode): String =
    if (record.isTextual) {
        record.textValue().also { require(it.startsWith(':')) { "Invalid Sarga operation selector: $it." } }
    } else {
        val module = sdkIdeText(record, "projectPath")
        val local = sdkIdeText(record, "localId")
        require(module.startsWith(':') && ':' !in local) { "Sarga published an invalid operation selector." }
        module.trimEnd(':') + ":" + local
    }
