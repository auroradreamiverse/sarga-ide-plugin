package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileHash
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleReview
import com.fasterxml.jackson.databind.node.ArrayNode
import java.nio.file.Files
import java.nio.file.Path

internal class ScaffoldModuleRegistrations(
    private val project: ScaffoldModuleProject,
) {
    fun changes(
        module: ScaffoldModuleReview,
        target: StarterTarget?,
        hasUndeclaredTargets: Boolean,
    ): List<FileChange> {
        val settings = ScaffoldValidator.settings(project.root)
        val before =
            checkNotNull(
                scaffoldInput(settings, MAX_SETTINGS_BYTES),
            ) { "The Gradle settings changed while reviewing the module." }
        return listOf(
            edit(settings, before, includeModule(before.decodeToString(throwOnInvalidSequence = true), module)),
            edit(
                project.root.resolve("sarga.project.json"),
                project.originalDeclaration,
                declaration(module, target, hasUndeclaredTargets),
            ),
        )
    }

    private fun includeModule(
        settings: String,
        module: ScaffoldModuleReview,
    ): String {
        val includeCalls = Regex("""(?m)(?<![\w.])(?:include|project)\s*(?:\(([^)]*)\)|[ \t]+([^\r\n]+))""")
        val id = Regex.escape(module.id)
        val literal = Regex("""["']$id["']""")
        require(includeCalls.findAll(settings).none { literal.containsMatchIn(it.value) }) {
            "The Gradle settings already register module '${module.id}'."
        }
        val newline = if ("\r\n" in settings) "\r\n" else "\n"
        return buildString {
            append(settings)
            if (settings.isNotEmpty() && !settings.endsWith('\n')) append(newline)
            append("include(${quoted(module.id)})", newline)
            if (module.directory != module.id.removePrefix(":").replace(':', '/')) {
                append("project(${quoted(module.id)}).projectDir = file(${quoted(module.directory)})", newline)
            }
        }
    }

    private fun declaration(
        module: ScaffoldModuleReview,
        target: StarterTarget?,
        hasUndeclaredTargets: Boolean,
    ): String {
        require(project.declaration != null || !hasUndeclaredTargets) {
            "Publish the existing Sarga project declarations before adding a module so its targets are preserved."
        }
        val graph = project.declaration?.deepCopy() ?: initialDeclaration()
        val modules = graph.path("projects") as ArrayNode
        modules.addObject().put("projectPath", module.id).put("directory", module.directory)
        if (target != null) {
            val targets = if (graph.has("targets")) graph.path("targets") else graph.putArray("targets")
            require(targets is ArrayNode && targets.none { it.path("id").asText() == module.targetId }) {
                "The Sarga project already contains the target '${module.targetId}'."
            }
            targets.add(moduleJson.valueToTree(targetDeclaration(target)))
        }
        return moduleJson.writerWithDefaultPrettyPrinter().writeValueAsString(graph) + "\n"
    }

    private fun initialDeclaration() =
        moduleJson.createObjectNode().apply {
            put("schemaVersion", 1)
            put("dialect", project.context.dialect.id)
            val modules = putArray("projects")
            for (parent in project.context.parents) {
                val directory = project.root.relativize(Path.of(parent.directory)).joinToString("/")
                modules.addObject().put("projectPath", parent.id).put("directory", directory)
            }
            putArray("targets")
        }

    private fun edit(
        path: Path,
        before: ByteArray?,
        after: String,
    ) = FileChange(
        path.toUri(),
        before?.let { FileHash("sha256", scaffoldDigest(it)) },
        Bytes(after.encodeToByteArray()),
        executable = before != null && Files.isExecutable(path),
    )
}

private const val MAX_SETTINGS_BYTES = 2L * 1024 * 1024
