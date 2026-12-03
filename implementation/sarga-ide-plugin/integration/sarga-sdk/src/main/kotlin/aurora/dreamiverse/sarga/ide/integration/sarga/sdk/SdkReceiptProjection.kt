package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptProjectionKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptProjectionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptProjectionValue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptProvenance
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptSourceAnchor
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptSourceRange
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI

internal object SdkReceiptProjection {
    fun decode(ref: ArtefactRef, selection: ReceiptProjectionSelection, page: JsonNode): Page<ReceiptProjectionValue> {
        require(page.sdkText("kind") == selection.kind.wireId && page.path("version").isInt &&
            page.path("version").intValue() == selection.version)
        val items = page.sdkRecords("items")
        require(items.size() <= selection.limit)
        val cursor = page.get("nextCursor")?.textValue()
        require(cursor == null || cursor.isNotBlank() && cursor != selection.cursor)
        return Page(items.map { decodeRecord(ref, selection.kind, it) }, cursor, page.sdkText("revision"))
    }

    private fun decodeRecord(ref: ArtefactRef, kind: ReceiptProjectionKind, record: JsonNode): ReceiptProjectionValue {
        val provenance = when (record.sdkText("provenance")) {
            "recorded" -> ReceiptProvenance.RECORDED
            "reconstructed" -> ReceiptProvenance.RECONSTRUCTED
            else -> throw IllegalArgumentException("Invalid receipt provenance.")
        }
        val authored = record.sdkRecords("authored").map(::source)
        return when (kind) {
            ReceiptProjectionKind.PLAN_DECLARATIONS -> ReceiptProjectionValue.Declaration(record.sdkText("declarationId"),
                record.sdkText("declarationKind"), provenance, authored)
            ReceiptProjectionKind.JVM_API -> ReceiptProjectionValue.JvmType(record.sdkText("binaryName"),
                record.sdkRecords("memberSignatures").map { requireNotNull(it.textValue()) },
                record.get("superclass")?.textValue(), record.sdkRecords("interfaces").map { requireNotNull(it.textValue()) },
                provenance, authored)
            ReceiptProjectionKind.NATIVE_INVENTORY -> {
                val locator = record.sdkText("relativeLocator")
                require(locator.isNotBlank() && '\\' !in locator && ':' !in locator &&
                    locator.split('/').none { it.isEmpty() || it == "." || it == ".." })
                val digest = record.get("digest")?.textValue()
                require(digest == null || digest.matches(Regex("[0-9a-f]{64}")))
                ReceiptProjectionValue.NativeEntry(record.sdkText("entryId"), locator, record.sdkText("entryKind"),
                    digest, record.get("childReceiptId")?.textValue(), provenance, authored)
            }
            ReceiptProjectionKind.PREVIEW_CAPABILITIES -> {
                val source = record.sdkText("sourceReceiptId")
                val availability = record.sdkText("availability")
                require(source == ref.receiptId && availability in setOf("current", "replaced", "moved", "removed", "unavailable"))
                ReceiptProjectionValue.Preview(record.sdkText("mediaType"), source, availability, provenance, authored)
            }
        }
    }

    private fun source(record: JsonNode): ReceiptSourceAnchor {
        val uri = URI.create(record.sdkText("uri"))
        require(uri.isAbsolute)
        val revision = record.get("revision")?.textValue()
        fun coordinate(value: JsonNode, field: String): Int =
            value.required(field).also { require(it.isInt && it.intValue() >= 0) }.intValue()
        val range = record.get("range")?.let { location ->
            require(location.sdkText("uri") == uri.toASCIIString() && location.sdkText("revision") == revision)
            val start = location.required("start")
            val end = location.required("end")
            val result = ReceiptSourceRange(coordinate(start, "line"), coordinate(start, "character"),
                coordinate(end, "line"), coordinate(end, "character"))
            require(result.endLine > result.startLine ||
                result.endLine == result.startLine && result.endCharacter >= result.startCharacter)
            result
        }
        val line = record.get("line")?.also { require(it.isInt && it.intValue() > 0) }?.intValue()
        val column = record.get("column")?.also { require(line != null && it.isInt && it.intValue() > 0) }?.intValue()
        return ReceiptSourceAnchor(uri, revision, range, line, column)
    }
}
