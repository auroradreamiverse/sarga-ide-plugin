package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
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
    private val declarations = root.resolve("sarga.run.json")

    fun page(
        target: TargetRef,
        term: String?,
        cursor: String?,
        execute: (List<String>) -> SdkReply = { channel.execute(it) },
    ): Result<Page<PipelineEntry>> = try {
        val search = term?.takeUnless(String::isBlank)
        val command = if (search == null) "list" else "search"
        if ("run pipeline $command" in channel.commands) {
            load(target, command, search, cursor, execute)
        } else {
            channel.unsupported("pipeline $command")
        }
    } catch (failure: Exception) {
        sdkFailure("pipeline.catalogue", failure, "The CLI catalogue could not be read.")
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
        command: String,
        term: String?,
        cursor: String?,
        execute: (List<String>) -> SdkReply,
    ): Result<Page<PipelineEntry>> {
        val revision = revision()
        val queryPin = queryPin(target, term, revision)
        val page = pageNumber(cursor, queryPin)
            ?: return sdkFailure("pipeline.cursor", "The pipeline catalogue or search selection has changed.")
        val pageSize = SdkCataloguePage.PAGE_SIZE.toString()
        val arguments = listOf("-C", root.toString(), "run", "pipeline", command) + listOfNotNull(term) +
            listOf("--format", "json", "--sort", "id", "--page-size", pageSize, "--page", page.toString())
        val reply = execute(arguments)
        val result =
            when {
                revision != revision() -> null
                reply.exitCode != 0 -> reports.failure(reply, target)
                else -> projectPage(target, reply.output, page, queryPin, revision)
            }
        return if (result != null && revision == revision()) {
            result
        } else {
            sdkFailure("pipeline.catalogue-changed", "Refresh the changed pipeline registration.")
        }
    }

    private fun projectPage(
        target: TargetRef,
        output: String,
        page: Int,
        queryPin: String,
        revision: String,
    ): Result<Page<PipelineEntry>> {
        val response = SdkCataloguePage.read(output, page, "The CLI returned an invalid pipeline catalogue page.")
        if (page > response.pageCount.coerceAtLeast(1)) {
            return sdkFailure("pipeline.cursor", "The requested pipeline page is no longer available.")
        }
        val entries = response.rows.map { entry(it, target, revision) }
        require(entries.distinctBy(PipelineEntry::id).size == entries.size) { "The CLI returned duplicate pipeline IDs." }
        val next = if (page < response.pageCount) "$queryPin:${page + 1}" else null
        return Result.success(Page(entries, next, revision))
    }

    private fun entry(row: JsonNode, target: TargetRef, revision: String): PipelineEntry {
        val id = requiredText(row, "id")
        val origin = requiredText(row, "origin")
        val status = row.path("runnable")
        require(status.isBoolean) { "The pipeline $id lacks a runnable status." }
        val runnable = status.booleanValue()
        val reportedVersion = row.path("version")
        val version =
            if (!runnable && reportedVersion.isTextual) {
                reportedVersion.textValue().takeUnless(String::isBlank)
            } else {
                reportedVersion.takeIf { it.isIntegralNumber && it.canConvertToInt() && it.intValue() > 0 }?.asText()
            }
        requireNotNull(version) { "The pipeline $id lacks a valid version." }
        val reported = row.path("source")
        require(reported.isTextual || reported.isMissingNode || reported.isNull) {
            "The pipeline $id has an invalid source location."
        }
        val path =
            if (reported.isTextual) {
                checkedFile(Path.of(reported.textValue()))
            } else if (runnable) {
                require(origin == declarations.fileName.toString()) {
                    "The runnable pipeline $id lacks a project registration receipt."
                }
                checkedFile(declarations)
            } else {
                null
            }
        val ref = path?.let {
            val format = if (it == declarations) "pipeline-registration" else it.fileName.toString().substringAfterLast('.')
            ArtefactRef(it.toUri(), format, artefactDigest(it), target, null, null)
        }
        return PipelineEntry(id, requiredText(row, "name"), version, origin, runnable, ref, revision)
    }

    private fun checkedFile(file: Path): Path {
        val path = root.resolve(file).toRealPath()
        require(path.startsWith(root)) { "The pipeline file is outside the workspace: $file" }
        require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Select a regular pipeline file: $file" }
        return path
    }

    private fun pageNumber(cursor: String?, queryPin: String): Int? {
        if (cursor == null) return 1
        return cursor.substringAfter(':', "").toIntOrNull()?.takeIf { it > 1 && cursor.substringBefore(':') == queryPin }
    }

    private fun queryPin(
        target: TargetRef,
        term: String?,
        revision: String,
    ): String {
        val identity =
            listOf(
                revision,
                target.workspace.id,
                target.workspace.root.toASCIIString(),
                target.workspace.revision.toString(),
                target.module,
                target.target,
                target.sdk,
                target.graphFingerprint,
                target.dialect.id,
                term.orEmpty(),
            )
        return hash(identity.joinToString("") { value -> "${value.length}:$value" })
    }

    /** Pins the project declarations used by the native catalogues. */
    fun revision(): String {
        val pins =
            listOf("sarga.build.json", "sarga.run.json", "sarga.project.json").joinToString("|") { name ->
                val file = root.resolve(name)
                if (Files.notExists(file, NOFOLLOW_LINKS)) {
                    "$name:absent"
                } else {
                    "$name:${artefactDigest(checkedFile(file))}"
                }
            }
        return hash(pins)
    }

    private fun requiredText(node: JsonNode, key: String): String =
        requireNotNull(node.path(key).takeIf(JsonNode::isTextual)?.textValue()?.takeIf(String::isNotBlank)) {
            "The CLI pipeline catalogue row lacks $key."
        }

    private fun hash(value: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
}
