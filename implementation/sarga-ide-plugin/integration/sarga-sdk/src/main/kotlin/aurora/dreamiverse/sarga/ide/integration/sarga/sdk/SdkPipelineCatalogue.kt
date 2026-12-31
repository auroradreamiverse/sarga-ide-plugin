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
    private val projectRoot: Path? = null,
) {
    fun page(
        target: TargetRef,
        term: String?,
        cursor: String?,
        execute: (List<String>) -> SdkReply = { channel.execute(it) },
    ): Result<Page<PipelineEntry>> = try {
        val search = term?.takeUnless(String::isBlank)
        val command = if (search == null) "list" else "search"
        if ("run pipeline $command" in channel.commands) {
            load(projectRoot ?: SdkBuildScope.resolve(target).root, target, command, search, cursor, execute)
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
        val term = id.takeIf { "run pipeline search" in channel.commands }
        do {
            when (val result = page(target, term, cursor, execute)) {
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
        root: Path,
        target: TargetRef,
        command: String,
        term: String?,
        cursor: String?,
        execute: (List<String>) -> SdkReply,
    ): Result<Page<PipelineEntry>> {
        val revision = revision(root)
        val queryPin = queryPin(root, target, term, revision)
        val page = pageNumber(cursor, queryPin)
            ?: return sdkFailure("pipeline.cursor", "The pipeline catalogue or search selection has changed.")
        val pageSize = SdkCataloguePage.PAGE_SIZE.toString()
        val arguments = listOf("-C", root.toString(), "run", "pipeline", command) + listOfNotNull(term) +
            listOf("--format", "json", "--sort", "id", "--page-size", pageSize, "--page", page.toString())
        val reply = execute(arguments)
        val result =
            when {
                revision != revision(root) -> null
                reply.exitCode != 0 -> reports.failure(reply, target)
                else -> projectPage(root, target, reply.output, page, queryPin, revision)
            }
        return if (result != null && revision == revision(root)) {
            result
        } else {
            sdkFailure("pipeline.catalogue-changed", "Refresh the changed pipeline registration.")
        }
    }

    private fun projectPage(
        root: Path,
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
        val entries = response.rows.map { entry(root, it, target, revision) }
        require(entries.distinctBy(PipelineEntry::id).size == entries.size) { "The CLI returned duplicate pipeline IDs." }
        val next = if (page < response.pageCount) "$queryPin:${page + 1}" else null
        return Result.success(Page(entries, next, revision))
    }

    private fun entry(
        root: Path,
        row: JsonNode,
        target: TargetRef,
        revision: String,
    ): PipelineEntry {
        val id = requiredText(row, "id")
        val origin = requiredText(row, "origin")
        val status = row.path("runnable")
        if (status.isMissingNode && row.path("version").isMissingNode) {
            val runnable = requiredText(row, "type") == "pipeline" && id.startsWith(':')
            val path = if (runnable) publishedSource(root, id, origin) else null
            return PipelineEntry(id, requiredText(row, "name"), "", origin, runnable, sourceRef(path, target), revision)
        }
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
                checkedFile(root, Path.of(reported.textValue()))
            } else if (runnable) {
                require(origin == RUN_DECLARATIONS) {
                    "The runnable pipeline $id lacks a project registration receipt."
                }
                publishedSource(root, id, origin)
            } else {
                null
            }
        return PipelineEntry(
            id,
            requiredText(row, "name"),
            version,
            origin,
            runnable,
            sourceRef(path, target),
            revision,
        )
    }

    private fun publishedSource(
        root: Path,
        id: String,
        origin: String,
    ): Path {
        val source =
            if (origin == RUN_DECLARATIONS) {
                val manifest = checkedFile(root, Path.of(RUN_DECLARATIONS))
                val declarations = Files.newInputStream(manifest, NOFOLLOW_LINKS).use(sdkIdeJson::readTree)
                val matches =
                    declarations.path("pipelines").filter { row ->
                        val selector = row.path("id")
                        val publishedId =
                            if (selector.isTextual) {
                                selector.textValue()
                            } else {
                                val project =
                                    selector
                                        .path("projectPath")
                                        .textValue()
                                        .orEmpty()
                                        .trimEnd(':')
                                "$project:${selector.path("localId").textValue().orEmpty()}"
                            }
                        publishedId == id
                    }
                require(matches.size <= 1) { "The pipeline $id has multiple project registrations." }
                matches.singleOrNull()?.path("source")?.textValue() ?: return manifest
            } else {
                origin
            }
        val module = id.substringBeforeLast(':').removePrefix(":").replace(':', '/')
        val relative = Path.of(source)
        require(!relative.isAbsolute && relative.none { it.toString() in setOf(".", "..") }) {
            "The published pipeline $id must use a project-relative source."
        }
        return checkedFile(root, Path.of(module).resolve(relative))
    }

    private fun sourceRef(
        path: Path?,
        target: TargetRef,
    ): ArtefactRef? =
        path?.let {
            val name = it.fileName.toString()
            val format = if (name == RUN_DECLARATIONS) "pipeline-registration" else name.substringAfterLast('.')
            ArtefactRef(it.toUri(), format, artefactDigest(it), target, null, null)
        }

    private fun checkedFile(
        root: Path,
        file: Path,
    ): Path {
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
        root: Path,
        target: TargetRef,
        term: String?,
        revision: String,
    ): String {
        val identity =
            listOf(
                revision,
                root.toUri().toASCIIString(),
                target.workspace.id,
                target.workspace.root.toASCIIString(),
                target.workspace.revision.toString(),
                target.module,
                target.target,
                target.sdk,
                channel.handle,
                channel.revision,
                target.graphFingerprint,
                target.dialect.id,
                term.orEmpty(),
            )
        return hash(identity.joinToString("") { value -> "${value.length}:$value" })
    }

    /** Pins the project declarations used by the native catalogues. */
    fun revision(root: Path): String {
        val pins =
            listOf(
                "sarga.build.json",
                RUN_DECLARATIONS,
                "sarga.project.json",
                "build/sarga/run-graph.json",
            ).joinToString("|") { name ->
                val file = root.resolve(name)
                if (Files.notExists(file, NOFOLLOW_LINKS)) {
                    "$name:absent"
                } else {
                    "$name:${artefactDigest(checkedFile(root, file))}"
                }
            }
        return hash(pins)
    }

    private companion object {
        const val RUN_DECLARATIONS = "sarga.run.json"
    }
}

private fun requiredText(
    node: JsonNode,
    key: String,
): String =
    requireNotNull(
        node
            .path(key)
            .takeIf(JsonNode::isTextual)
            ?.textValue()
            ?.takeIf(String::isNotBlank),
    ) {
        "The CLI pipeline catalogue row lacks $key."
    }

private fun hash(value: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
