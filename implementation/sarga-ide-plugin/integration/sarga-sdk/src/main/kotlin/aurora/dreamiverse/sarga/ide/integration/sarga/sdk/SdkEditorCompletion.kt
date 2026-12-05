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
        catalogueModules: Map<String, String>,
    ): Result<SemanticContext> =
        try {
            val document = SdkEditorDocument(source)
            val payload =
                mapOf(
                    "documents" to listOf(document.payload()),
                    "cursor" to document.wireRange(Range(offset, offset)),
                )
            val reply =
                channel.editorScope(source.target) { session, selected ->
                    session.editor(selected, "editor.complete") { requests ->
                        when (val native = requests.query("editor.complete", payload)) {
                            is Result.Failure -> {
                                native
                            }

                            is Result.Success -> {
                                Result.success(
                                    native.value to session.editorExports.visible(requests, catalogueModules),
                                )
                            }
                        }
                    }
                }
            when (reply) {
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
        completion: Pair<JsonNode, SdkExportVisibility>,
    ): SemanticContext {
        val (page, exports) = completion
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
        val receiver = records.map { it.get("receiver")?.textValue() }.distinct().singleOrNull()
        val canonicalReceiver =
            records
                .mapNotNull { record ->
                    record.get("exportId")?.textValue()?.let(exports.receivers::get)
                }.distinct()
                .singleOrNull()
        val expectedTypes = records.map { it.get("expectedType")?.textValue() }.distinct()
        return SemanticContext(
            source,
            offset,
            canonicalReceiver ?: receiver,
            expectedTypes.singleOrNull(),
            symbols,
            exports.visibleIds ?: records.mapNotNull { it.get("exportId")?.textValue() }.toSet(),
            moduleFingerprints = exports.fingerprints,
            incomplete = exports.loading || page.get("nextCursor")?.textValue() != null,
            catalogueDiagnostics = exports.diagnostics,
            catalogueResultTypes = exports.resultTypes,
        )
    }

    private fun sourceEdit(
        document: SdkEditorDocument,
        edit: JsonNode,
    ): SourceEdit = SourceEdit(document.span(edit.required("range")), edit.sdkText("replacement"))
}
