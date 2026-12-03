package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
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
        val records = page.sdkRecords("items")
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
        return SemanticContext(
            source,
            offset,
            receivers.singleOrNull(),
            expectedTypes.singleOrNull(),
            symbols,
            records.mapNotNull { it.get("exportId")?.textValue() }.toSet(),
            // The wire fingerprint identifies a compiler snapshot.
            // Match generated templates only with a public API fingerprint.
            moduleFingerprints = emptyMap(),
            incomplete = page.get("nextCursor")?.textValue() != null,
        )
    }

    private fun sourceEdit(
        document: SdkEditorDocument,
        edit: JsonNode,
    ): SourceEdit = SourceEdit(document.span(edit.required("range")), edit.sdkText("replacement"))
}
