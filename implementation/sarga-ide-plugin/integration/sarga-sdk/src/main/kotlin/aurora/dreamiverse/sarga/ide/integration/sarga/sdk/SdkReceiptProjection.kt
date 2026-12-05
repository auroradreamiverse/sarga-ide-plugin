package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactAuthoredReference
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactSourceRange
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI

/** Projects the SDK's read-only receipt view without manufacturing source or child receipt metadata. */
internal object SdkReceiptProjection {
    fun payload(query: ArtefactProjectionQuery): Map<String, Any> =
        buildMap {
            put("kind", query.kind)
            put("version", query.version)
            query.cursor?.let { put("cursor", it) }
            query.limit?.let { put("limit", it) }
        }

    fun read(
        query: ArtefactProjectionQuery,
        value: JsonNode,
    ): ArtefactProjection {
        val kind = sdkIdeText(value, "kind")
        val version = value.required("version")
        require(kind == query.kind && version.isInt && version.intValue() == query.version) {
            "The SDK returned a different receipt projection."
        }
        val next = if (value.has("nextCursor")) sdkIdeText(value, "nextCursor") else null
        require(
            next == null || next != query.cursor,
        ) { "The receipt projection cursor did not advance." }
        val items = value.items("items")
        require(
            items.size() <= (query.limit ?: DEFAULT_LIMIT),
        ) { "The receipt projection exceeded the selected page size." }
        return ArtefactProjection(
            kind,
            query.version,
            sdkIdeText(value, "revision"),
            items.map { item(kind, it) },
            next,
        )
    }

    private fun item(
        kind: String,
        record: JsonNode,
    ): ArtefactProjectionItem {
        val provenance = sdkIdeText(record, "provenance")
        require(provenance in setOf("recorded", "reconstructed")) { "Sarga returned an unknown receipt provenance." }
        val sources = record.items("authored").map(::source)
        return when (kind) {
            "planDeclarations" -> {
                ArtefactProjectionItem(
                    sdkIdeText(record, "declarationId"),
                    sdkIdeText(record, "declarationKind"),
                    provenance,
                    sources,
                )
            }

            "jvmApi" -> {
                ArtefactProjectionItem(
                    sdkIdeText(record, "binaryName"),
                    kind,
                    provenance,
                    sources,
                    attributes =
                        buildMap {
                            record.optionalText("superclass")?.let { put("superclass", it) }
                            put("interfaces", record.strings("interfaces").joinToString(", "))
                        },
                    members = record.strings("memberSignatures"),
                )
            }

            "nativeInventory" -> {
                ArtefactProjectionItem(
                    sdkIdeText(record, "entryId"),
                    sdkIdeText(record, "entryKind"),
                    provenance,
                    sources,
                    relativeLocator = relativeLocator(record),
                    digest =
                        record.optionalText("digest")?.also { digest ->
                            require(digest.matches(sha256)) { "Sarga returned an invalid native inventory digest." }
                        },
                    relatedReceiptId = record.optionalText("childReceiptId"),
                )
            }

            "previewCapabilities" -> {
                ArtefactProjectionItem(
                    sdkIdeText(record, "mediaType"),
                    kind,
                    provenance,
                    sources,
                    relatedReceiptId = sdkIdeText(record, "sourceReceiptId"),
                    attributes = mapOf("availability" to sdkIdeText(record, "availability")),
                )
            }

            else -> {
                error("The SDK returned an unknown receipt projection kind.")
            }
        }
    }

    private fun relativeLocator(record: JsonNode): String {
        val locator = sdkIdeText(record, "relativeLocator")
        require(locator.isNotBlank() && !locator.startsWith('/') && ':' !in locator && '\\' !in locator) {
            "Sarga returned an invalid native inventory locator."
        }
        require(
            locator.split('/').none {
                it.isBlank() || it == "." || it == ".."
            },
        ) { "The native inventory path escapes its receipt." }
        return locator
    }

    private fun source(record: JsonNode): ArtefactAuthoredReference {
        val uri = URI(sdkIdeText(record, "uri"))
        require(uri.isAbsolute) { "Sarga returned an invalid source URI." }
        val revision = record.optionalText("revision")
        val range = record.get("range")?.takeUnless(JsonNode::isNull)?.let { coordinates(uri, revision, it) }
        val line = record.nonnegativeLong("line")?.let(Math::toIntExact)
        val column = record.nonnegativeLong("column")?.let(Math::toIntExact)
        require(
            line != 0 && column != 0 && (column == null || line != null),
        ) { "Sarga returned invalid source coordinates." }
        return ArtefactAuthoredReference(uri, revision, line, column, range)
    }

    private fun coordinates(
        uri: URI,
        revision: String?,
        range: JsonNode,
    ): ArtefactSourceRange {
        require(URI(sdkIdeText(range, "uri")) == uri && range.optionalText("revision") == revision) {
            "The projected range belongs to another source revision."
        }
        val start = range.required("start")
        val end = range.required("end")
        val startLine = position(start, "line")
        val startCharacter = position(start, "character")
        val endLine = position(end, "line")
        val endCharacter = position(end, "character")
        require(endLine > startLine || (endLine == startLine && endCharacter >= startCharacter)) {
            "The projected source range ends before it starts."
        }
        return ArtefactSourceRange(startLine, startCharacter, endLine, endCharacter)
    }

    private fun position(
        node: JsonNode,
        field: String,
    ): Int = Math.toIntExact(checkNotNull(node.nonnegativeLong(field)))

    private fun JsonNode.optionalText(field: String): String? = if (hasNonNull(field)) sdkIdeText(this, field) else null

    private val sha256 = Regex("[0-9a-f]{64}")
    private const val DEFAULT_LIMIT = 50
}
