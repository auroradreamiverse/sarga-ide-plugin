package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublishedCompletionExport
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import com.fasterxml.jackson.databind.JsonNode

/** Preserves legal native proposals and their exact source edits through the completion service. */
internal class SdkEditorCompletion(
    private val channel: SdkConnection,
) {
    fun symbols(
        source: SourceSnapshot,
        offset: Int,
    ): Result<SemanticContext> =
        try {
            val document = SdkEditorDocument(source)
            val payload =
                mapOf(
                    "documents" to listOf(document.payload()),
                    "cursor" to document.wireRange(Range(offset, offset)),
                )
            when (val reply = channel.editorRequest(source.target, "editor.complete", payload)) {
                is Result.Failure -> reply
                is Result.Success -> Result.success(context(source, offset, document, reply.value))
            }
        } catch (failure: IllegalArgumentException) {
            sdkFailure("sdk.editor-completion", failure)
        }

    private fun context(
        source: SourceSnapshot,
        offset: Int,
        document: SdkEditorDocument,
        page: JsonNode,
    ): SemanticContext {
        val records = page.sdkRecords("items").toList()
        val symbols =
            records.map { item ->
                val primary = sourceEdit(document, item.required("edit"))
                CompletionItem(
                    item.sdkText("symbolId"),
                    item.sdkText("name"),
                    item.sdkText("signature"),
                    primary.replacement,
                    emptyList(),
                    emptyList(),
                    null,
                    primary,
                    item.sdkRecords("importEdits").map { sourceEdit(document, it) },
                )
            }
        val receivers = records.map { it.get("receiver")?.textValue() }.distinct()
        val expectedTypes = records.map { it.get("expectedType")?.textValue() }.distinct()
        val published = try {
            publishedExports(source, records)
        } catch (_: IllegalArgumentException) {
            emptyMap()
        }
        return SemanticContext(
            source,
            offset,
            receivers.singleOrNull(),
            expectedTypes.singleOrNull(),
            symbols,
            records.filter { it.get("moduleId")?.textValue() == null }
                .mapNotNull { it.get("exportId")?.textValue() }.toSet() + published.keys,
            moduleFingerprints = published.values.associate { it.moduleId to it.moduleFingerprint },
            incomplete = page.get("nextCursor")?.textValue() != null,
            publishedExports = published,
        )
    }

    private fun publishedExports(
        source: SourceSnapshot,
        candidates: List<JsonNode>,
    ): Map<String, PublishedCompletionExport> {
        val expected = candidates.filter { it.get("moduleId")?.isTextual == true }.associateBy { it.sdkText("exportId") }
        if (expected.isEmpty()) return emptyMap()
        val moduleIds = expected.values.map { it.sdkText("moduleId") }.distinct()
        val exports = linkedMapOf<String, PublishedCompletionExport>()
        val pending = expected.keys.toMutableSet()
        val visited = mutableSetOf<String>()
        var cursor: String? = null
        var revision: String? = null
        do {
            val payload = buildMap {
                put("moduleIds", moduleIds)
                put("limit", 100)
                cursor?.let { put("cursor", it) }
            }
            val reply = channel.editorRequest(source.target, "editor.exports.list", payload)
            if (reply !is Result.Success) return emptyMap()
            val page = reply.value
            val selected = page.sdkText("revision")
            if (revision != null && revision != selected) return emptyMap()
            revision = selected
            for (record in page.sdkRecords("items")) {
                val id = record.sdkText("exportId")
                if (!pending.remove(id)) continue
                val candidate = expected.getValue(id)
                val module = record.sdkText("moduleId")
                val fingerprint = record.sdkText("moduleFingerprint")
                if (record.sdkText("state") == "available" && module == candidate.sdkText("moduleId") &&
                    fingerprint == candidate.sdkText("moduleFingerprint")) {
                    exports[id] = PublishedCompletionExport(
                        module, fingerprint, record.sdkText("signature"), record.get("receiverType")?.textValue(),
                    )
                }
            }
            cursor = page.get("nextCursor")?.textValue()
        } while (pending.isNotEmpty() && cursor != null && visited.add(cursor))
        if (pending.isNotEmpty() && cursor != null) return emptyMap()
        val unambiguous = exports.values.groupBy { it.moduleId }.filterValues {
            it.map(PublishedCompletionExport::moduleFingerprint).distinct().size == 1
        }.keys
        return exports.filterValues { it.moduleId in unambiguous }
    }

    private fun sourceEdit(
        document: SdkEditorDocument,
        edit: JsonNode,
    ): SourceEdit = SourceEdit(document.span(edit.required("range")), edit.sdkText("replacement"))
}
