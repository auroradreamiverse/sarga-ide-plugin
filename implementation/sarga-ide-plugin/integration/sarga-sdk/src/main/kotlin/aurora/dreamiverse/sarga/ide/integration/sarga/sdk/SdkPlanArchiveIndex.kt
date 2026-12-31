package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactAuthoredReference
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Path
import java.util.jar.JarFile

/** Presents the packaged declaration index for archives with a provider-specific plan format. */
internal object SdkPlanArchiveIndex {
    fun hasSelectedPlan(
        path: Path,
        selector: String,
    ): Boolean =
        readEntries(path, 0, DEFAULT_PAGE_SIZE).any { record ->
            sdkIdeText(record, "target") == selector && declaration(record, emptyList()).relativeLocator != null
        }

    fun continues(query: ArtefactProjectionQuery): Boolean =
        query.kind == "planDeclarations" && query.ref.format == "sarga-plan-archive" &&
            query.cursor?.startsWith("$CURSOR_ROOT.") == true

    fun project(
        query: ArtefactProjectionQuery,
        opened: ArtefactView,
    ): Result<ArtefactView> {
        val path = Path.of(opened.ref.uri)
        if (artefactDigest(path) != query.ref.identity) return modifiedArtefact()
        val limit = query.limit ?: DEFAULT_PAGE_SIZE
        require(
            query.version == 1 && limit in 1..MAX_PAGE_SIZE,
        ) { "Select a supported archive projection and page size." }
        val revision = "$CURSOR_ROOT.${query.ref.identity}"
        val offset = offset(query.cursor, revision, limit)
        return if (offset == null) {
            sdkFailure("artefact.projection-cursor", "Select the continuation for this archive and page size.")
        } else {
            val entries = readEntries(path, offset, limit)
            val authored = opened.sources.map { ArtefactAuthoredReference(it, null, null, null, null) }
            val items = entries.take(limit).map { record -> declaration(record, authored) }
            val next = if (entries.size > limit) "$revision.$limit.${offset + limit}" else null
            if (artefactDigest(path) != query.ref.identity) {
                modifiedArtefact()
            } else {
                Result.success(
                    opened.copy(
                        projection = ArtefactProjection(query.kind, query.version, revision, items, next),
                        reconstructed = true,
                    ),
                )
            }
        }
    }

    private fun offset(
        cursor: String?,
        revision: String,
        limit: Int,
    ): Int? {
        if (cursor == null) return 0
        val prefix = "$revision.$limit."
        val number = cursor.removePrefix(prefix)
        return number.toIntOrNull()?.takeIf { cursor.startsWith(prefix) && it >= limit && it % limit == 0 }
    }

    private fun readEntries(
        path: Path,
        offset: Int,
        limit: Int,
    ): List<JsonNode> =
        JarFile(path.toFile(), false).use { archive ->
            val member = checkNotNull(archive.getJarEntry(INDEX)) { "The saved archive has no declaration index." }
            require(
                !member.isDirectory && member.size in 1..MAX_INDEX_BYTES.toLong(),
            ) { "Invalid plan archive index size." }
            val bytes = archive.getInputStream(member).use { input -> input.readNBytes(MAX_INDEX_BYTES + 1) }
            require(bytes.size <= MAX_INDEX_BYTES) { "Invalid plan archive index size." }
            val index = sdkIdeJson.readTree(bytes)
            val version = index.required("version")
            require(
                version.isIntegralNumber && version.canConvertToInt() && version.intValue() in 1..2,
            ) { "The saved archive uses an unsupported declaration index." }
            val entries = index.items("entries")
            require(
                offset == 0 || offset < entries.size(),
            ) { "The saved archive continuation is past the end of the index." }
            entries
                .asSequence()
                .drop(offset)
                .take(limit + 1)
                .toList()
        }

    private fun declaration(
        record: JsonNode,
        authored: List<ArtefactAuthoredReference>,
    ): ArtefactProjectionItem {
        val member = sdkIdeText(record, "path")
        val digest = sdkIdeText(record, "sha256")
        require(
            member.startsWith("META-INF/sarga/plans/") &&
                member.substringAfterLast('/').endsWith(".splan") && member.split('/').none { it == ".." },
        ) { "Invalid archived plan member." }
        require(digest.matches(SHA256)) { "Invalid archived plan digest." }
        return ArtefactProjectionItem(
            sdkIdeText(record, "target"),
            "plan",
            "reconstructed",
            authored,
            relativeLocator = member,
            digest = digest,
            attributes =
                buildMap {
                    record
                        .path("rebuild")
                        .path("class")
                        .textValue()
                        ?.let { put("providerClass", it) }
                    record
                        .path("rebuild")
                        .path("model")
                        .textValue()
                        ?.let { put("modelTarget", it) }
                },
        )
    }

    private const val CURSOR_ROOT = "archive-index-v1"
    private const val INDEX = "META-INF/sarga/plans/index.json"
    private const val MAX_INDEX_BYTES = 4 * 1024 * 1024
    private const val MAX_PAGE_SIZE = 100
    private const val DEFAULT_PAGE_SIZE = 50
    private val SHA256 = Regex("[0-9a-f]{64}")
}
