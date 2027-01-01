package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersionDraft
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersionEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersions
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Reads Sarga's documented project files and prepares edits that the native editor owns. */
class ProjectToolVersionFiles {
    /** Read the effective source for this project or return a visible declaration diagnostic. */
    fun read(workspace: WorkspaceRef): ProjectToolVersions =
        runCatching { declaration(Path.of(workspace.root)).view }.getOrElse { failure ->
            if (failure is Error) throw failure
            ProjectToolVersions("invalid", reason = failure.message ?: "Cannot read project tool settings.")
        }

    /** Check the saved source and propose a local edit without writing project files. */
    fun preview(draft: ProjectToolVersionDraft): ProjectToolVersionEdit {
        validate(draft.tool)
        val current = declaration(Path.of(draft.workspace.root))
        val view = current.view
        check(view.owner == "authored" && view.revision == draft.revision) {
            "The tool declaration changed. Reopen Tools and review the current settings."
        }
        val record = checkNotNull(current.record)
        val text = checkNotNull(current.text)
        val before = view.tools.firstOrNull { it.toolId == draft.tool.toolId }
        val rows = record.getAsJsonArray("tools") ?: JsonArray()
        val previousIndex = view.tools.indexOfFirst { it.toolId == draft.tool.toolId }
        val replacement =
            json.toJsonTree(draft.tool).asJsonObject.apply {
                val previous = rows.getOrNull(previousIndex)?.asJsonObject
                previous?.entrySet()?.filter { it.key !in toolFields }?.forEach { add(it.key, it.value) }
            }
        if (previousIndex < 0) rows.add(replacement) else rows.set(previousIndex, replacement)
        val span = authoredToolArray(text)
        val endOfObject = text.indexOfLast { it == '}' }
        val insertion = text.take(endOfObject).trimEnd().length
        val start = span?.first ?: insertion
        val end = span?.last?.plus(1) ?: insertion
        val values = json.toJson(rows).replace("\n", "\n  ")
        val separator = if (record.size() == 0) "" else ","
        val tail = if (insertion == endOfObject) "\n" else ""
        val after = if (span == null) "$separator\n  \"tools\": $values$tail" else values
        return ProjectToolVersionEdit(
            draft.workspace,
            checkNotNull(view.source),
            draft.revision,
            start,
            end,
            after,
            before,
            draft.tool,
        )
    }

    private fun declaration(root: Path): Declaration {
        val authored = root.resolve("sarga.run.json")
        val authoredPresent = !Files.notExists(authored, NOFOLLOW_LINKS)
        val graph = root.resolve("build/sarga/run-graph.json")
        val buildFile =
            listOf("build.gradle.kts", "build.gradle")
                .map(root::resolve)
                .firstOrNull { Files.isRegularFile(it, NOFOLLOW_LINKS) && it.toRealPath() == it }
        if (!Files.notExists(graph, NOFOLLOW_LINKS)) {
            val data = parse(readText(graph))
            check(
                data.keySet() == graphKeys && data["schemaVersion"]?.toString() == "1" &&
                    data["build"]?.isJsonObject == true && data["run"]?.isJsonObject == true,
            ) {
                "Unsupported published Gradle run graph."
            }
            val run = data.getAsJsonObject("run")
            if (run.has("tools") || !authoredPresent) {
                return Declaration(ProjectToolVersions("gradle", buildFile?.toUri(), tools = tools(run)))
            }
        }
        return if (authoredPresent) {
            authoredDeclaration(authored)
        } else {
            Declaration(
                ProjectToolVersions("missing", buildFile?.toUri()),
            )
        }
    }

    private fun authoredDeclaration(authored: Path): Declaration {
        val text = readText(authored)
        val record = parse(text)
        val view = ProjectToolVersions("authored", authored.toUri(), digest(text), tools(record))
        return Declaration(view, text, record)
    }

    private fun readText(file: Path): String {
        check(
            Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath() == file,
        ) { "Invalid project declaration: $file" }
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        check(bytes.size <= MAX_BYTES) { "Project declaration exceeds the size limit: $file" }
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }

    private fun parse(text: String): JsonObject =
        JsonReader(text.reader()).use {
            it.strictness = Strictness.STRICT
            val record = JsonParser.parseReader(it).asJsonObject
            check(it.peek() == com.google.gson.stream.JsonToken.END_DOCUMENT) { "Invalid project declaration." }
            record
        }

    private fun tools(record: JsonObject): List<ProjectToolVersion> {
        val entries = record["tools"] ?: return emptyList()
        check(entries.isJsonArray) { "Tool settings must be an array." }
        val ids = mutableSetOf<String>()
        return entries.asJsonArray.map { row ->
            json.fromJson(row, ProjectToolVersion::class.java).also {
                validate(it)
                check(ids.add(it.toolId)) { "Tool ${it.toolId} is declared more than once." }
            }
        }
    }

    private fun validate(tool: ProjectToolVersion) {
        require(tool.toolId.matches(toolId)) { "Enter a valid tool ID." }
        val minimum = version(tool.minVersion)
        val maximum = version(tool.maxVersion)
        require(minimum <= maximum) { "Minimum version must be less than or equal to maximum version." }
        val paths = listOfNotNull(tool.executablePath, tool.installationPath)
        require(
            paths.size <= 1 &&
                paths.all {
                    Path.of(it).isAbsolute
                },
        ) { "Choose one absolute host path or use Setup registrations." }
    }

    private fun version(value: String): TripleVersion {
        val digits =
            numericVersion
                .matchEntire(value)
                ?.groupValues
                ?.drop(1)
                ?.map { it.toIntOrNull() }
        require(digits != null && digits.all { it != null }) { "Enter a numeric version in major.minor.patch form." }
        return TripleVersion(digits.filterNotNull())
    }

    private data class TripleVersion(
        val parts: List<Int>,
    ) : Comparable<TripleVersion> {
        override fun compareTo(other: TripleVersion): Int =
            parts
                .zip(other.parts)
                .firstNotNullOfOrNull { (left, right) -> left.compareTo(right).takeUnless { it == 0 } } ?: 0
    }

    private data class Declaration(
        val view: ProjectToolVersions,
        val text: String? = null,
        val record: JsonObject? = null,
    )

    private companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
        val graphKeys = setOf("schemaVersion", "build", "run")
        val toolFields = setOf("toolId", "minVersion", "maxVersion", "executablePath", "installationPath")
        val toolId = Regex("[A-Za-z][A-Za-z0-9_.-]{0,127}")
        val numericVersion = Regex("([0-9]+)\\.([0-9]+)\\.([0-9]+)")
        val json = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

        fun digest(text: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()))
    }
}

private fun JsonArray.getOrNull(index: Int) = if (index in 0 until size()) get(index) else null
