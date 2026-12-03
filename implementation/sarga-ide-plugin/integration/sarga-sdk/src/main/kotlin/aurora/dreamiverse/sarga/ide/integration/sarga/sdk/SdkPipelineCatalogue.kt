package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal class SdkPipelineCatalogue(
    private val channel: SdkConnection,
    private val reports: SdkResultMapper,
    private val root: Path,
) {
    private val json = ObjectMapper()
    private val declarations = root.resolve("sarga.run.json")

    fun page(
        target: TargetRef,
        term: String?,
        cursor: String?,
        execute: (List<String>) -> SdkReply = { channel.execute(it) },
    ): Result<Page<PipelineEntry>> = try {
        load(target, term, cursor, execute)
    } catch (failure: Exception) {
        sdkFailure("pipeline.catalogue", failure.message ?: "The CLI catalogue could not be read.")
    }

    fun find(
        target: TargetRef,
        id: String,
        execute: (List<String>) -> SdkReply = { channel.execute(it) },
    ): Result<PipelineEntry?> {
        var cursor: String? = null
        var found: PipelineEntry?
        do {
            when (val result = page(target, id, cursor, execute)) {
                is Result.Failure -> {
                    return result
                }

                is Result.Success -> {
                    val page = result.value
                    found = page.items.firstOrNull { it.id == id }
                    cursor = page.next
                }
            }
        } while (found == null && cursor != null)
        return Result.success(found)
    }

    private fun load(
        target: TargetRef,
        term: String?,
        cursor: String?,
        execute: (List<String>) -> SdkReply,
    ): Result<Page<PipelineEntry>> {
        val command = if (term == null) "list" else "search"
        if ("run pipeline $command" !in channel.commands) return channel.unsupported("pipeline $command")
        val revision = revision()
        val queryPin = hash("$revision\n${term.orEmpty()}")
        val page = pageNumber(cursor, queryPin)
            ?: return sdkFailure("pipeline.cursor", "The pipeline catalogue or search selection has changed.")
        val arguments = listOf("-C", root.toString(), "run", "pipeline", command) + listOfNotNull(term) +
            listOf("--format", "json", "--sort", "id", "--page-size", "25", "--page", page.toString())
        val reply = execute(arguments)
        if (reply.exitCode != 0) return reports.failure(reply, target)
        val response = json.readTree(reply.output)
        val rows = response.path("rows")
        val count = response.path("pageCount")
        require(response.path("page").intValue() == page && rows.isArray && count.isIntegralNumber && count.intValue() >= 0) {
            "The CLI returned an invalid pipeline catalogue page."
        }
        val entries = rows.map { entry(it, target, revision) }
        require(entries.distinctBy(PipelineEntry::id).size == entries.size) { "The CLI returned duplicate pipeline IDs." }
        if (revision != revision()) return sdkFailure("pipeline.catalogue-changed", "Refresh the changed pipeline registration.")
        val next = if (page < count.intValue()) "$queryPin:${page + 1}" else null
        return Result.success(Page(entries, next, revision))
    }

    private fun entry(row: JsonNode, target: TargetRef, revision: String): PipelineEntry {
        val id = requiredText(row, "id")
        val origin = requiredText(row, "origin")
        val version = row.path("version").intValue()
        require(row.path("runnable").isBoolean && version > 0) { "The pipeline $id lacks a version or runnable status." }
        val runnable = row.path("runnable").booleanValue()
        val reported = row.path("source")
        val path = when {
            reported.isTextual -> checkedFile(Path.of(reported.textValue()))
            runnable && origin == declarations.fileName.toString() -> checkedFile(declarations)
            else -> null
        }
        val ref = path?.let {
            val format = if (it == declarations) "pipeline-registration" else it.fileName.toString().substringAfterLast('.')
            ArtefactRef(it.toUri(), format, artefactDigest(it), target, null, null)
        }
        return PipelineEntry(id, requiredText(row, "name"), version, origin, runnable, ref, revision)
    }

    private fun checkedFile(file: Path): Path {
        val path = root.resolve(file).toRealPath()
        require(path.startsWith(root) && Files.isRegularFile(path, NOFOLLOW_LINKS)) { "The pipeline file is outside the workspace: $file" }
        return path
    }

    private fun pageNumber(cursor: String?, queryPin: String): Int? {
        if (cursor == null) return 1
        return cursor.substringAfter(':', "").toIntOrNull()?.takeIf { it > 1 && cursor.substringBefore(':') == queryPin }
    }

    private fun revision(): String = hash(listOf("sarga.build.json", "sarga.run.json", "sarga.project.json")
        .joinToString("|") { name ->
            val file = root.resolve(name)
            if (Files.notExists(file, NOFOLLOW_LINKS)) "$name:absent" else "$name:${artefactDigest(checkedFile(file))}"
        })

    private fun requiredText(node: JsonNode, key: String): String =
        requireNotNull(node.path(key).takeIf(JsonNode::isTextual)?.textValue()?.takeIf(String::isNotBlank)) {
            "The CLI pipeline catalogue row lacks $key."
        }

    private fun hash(value: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
}
