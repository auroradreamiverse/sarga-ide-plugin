package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI

/** Requests edits from Sarga and only returns changes for snapshots supplied to that request. */
internal class SdkEditorEdits(
    private val channel: SdkConnection,
) {
    fun preview(query: SourceQuery): Result<EditPlan> =
        try {
            val kind = kinds[query.action]
            if (kind == null) {
                sdkFailure("sdk.unsupported", "The SDK cannot preview ${query.action} edits.")
            } else {
                preview(query, kind)
            }
        } catch (failure: IllegalArgumentException) {
            sdkFailure("sdk.editor-edits", failure)
        }

    private fun preview(
        query: SourceQuery,
        kind: String,
    ): Result<EditPlan> {
        val primary = SdkEditorDocument(query.source)
        val documents = (listOf(query.source) + query.relatedDocuments).associate { it.uri to SdkEditorDocument(it) }
        val selection = query.selection ?: query.offset?.let { Range(it, it) } ?: Range(0, query.source.text.length)
        val action = mutableMapOf("kind" to kind)
        if (kind != "format") {
            val replacement =
                requireNotNull(query.text?.takeUnless(String::isBlank)) { "Enter the requested replacement text." }
            require(kind != "addImport" || replacement.lineSequence().count() == 1) {
                "The installed Sarga SDK previews one import per request."
            }
            action["replacement"] = replacement
        }
        val payload =
            mapOf(
                "documents" to documents.values.map(SdkEditorDocument::payload),
                "selection" to primary.wireRange(selection),
                "action" to action,
            )
        return when (val reply = channel.editorRequest(query.source.target, "editor.edits.preview", payload)) {
            is Result.Failure -> {
                reply
            }

            is Result.Success -> {
                Result.success(
                    EditPlan(query.source.target, changes(reply.value, documents), emptyList()),
                )
            }
        }
    }

    private fun changes(
        reply: JsonNode,
        documents: Map<URI, SdkEditorDocument>,
    ): List<SourceEdit> =
        reply.sdkRecords("files").flatMap { record ->
            val uri = URI.create(record.sdkText("uri"))
            val document =
                requireNotNull(documents[uri]) { "Open the files in the SDK edit preview before applying changes." }
            document.verifyDocument(uri, record.sdkText("originalRevision"))
            record.sdkRecords("edits").map { edit ->
                SourceEdit(document.span(edit.required("range")), edit.sdkText("replacement"))
            }
        }

    private companion object {
        val kinds = mapOf("rename" to "rename", "format" to "format", "completion.imports" to "addImport")
    }
}
