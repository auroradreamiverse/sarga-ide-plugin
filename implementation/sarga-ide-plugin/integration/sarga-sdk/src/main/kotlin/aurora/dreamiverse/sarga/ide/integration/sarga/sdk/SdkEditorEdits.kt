package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEditAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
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
            previewRequest(query)
        } catch (failure: IllegalArgumentException) {
            sdkFailure("sdk.editor-edits", failure)
        }

    private fun previewRequest(query: SourceQuery): Result<EditPlan> {
        val primary = SdkEditorDocument(query.source)
        val sources = listOf(query.source) + query.relatedDocuments
        val documents = sources.associate { it.uri to SdkEditorDocument(it) }
        require(sources.size == documents.size) { "Send one revision of each editor document." }
        val selection = query.selection ?: query.offset?.let { Range(it, it) } ?: Range(0, query.source.text.length)
        val action = query.editAction?.let { action(it, sources, documents) } ?: legacyAction(query)
            ?: return sdkFailure("sdk.unsupported", "The SDK cannot preview ${query.action} edits.")
        val payload = mapOf(
            "documents" to documents.values.map(SdkEditorDocument::payload),
            "selection" to primary.wireRange(selection),
            "action" to action,
        )
        return when (val reply = channel.editorRequest(query.source.target, "editor.edits.preview", payload)) {
            is Result.Failure -> reply
            is Result.Success -> {
                val revision = reply.value.get("previewRevision")?.textValue()
                require(query.editAction == null || !revision.isNullOrBlank()) {
                    "Sarga did not return a revision for the selected edit preview."
                }
                Result.success(
                    EditPlan(query.source.target, changes(reply.value, documents), diagnostics(reply.value, documents), revision),
                )
            }
        }
    }

    private fun legacyAction(query: SourceQuery): Map<String, Any>? {
        val kind = kinds[query.action] ?: return null
        if (kind == "format") return mapOf("kind" to kind)
        val replacement = requireNotNull(query.text?.takeUnless(String::isBlank)) { "Enter the requested replacement text." }
        require(kind != "addImport" || replacement.lineSequence().count() == 1) {
            "The single-import action requires one qualified import."
        }
        return mapOf("kind" to kind, "replacement" to replacement)
    }

    private fun action(
        action: SourceEditAction, snapshots: List<SourceSnapshot>, documents: Map<URI, SdkEditorDocument>,
    ): Map<String, Any> {
        fun destination(span: SourceSpan): Map<String, Any> {
            val snapshot = requireNotNull(snapshots.singleOrNull { it.uri == span.uri }) { "Open the destination file first." }
            require(snapshot.version == span.revision) { "The destination document changed before the request." }
            return documents.getValue(span.uri).wireRange(span.range)
        }
        return when (action) {
            is SourceEditAction.QuickFix -> mapOf("kind" to "quickFix", "fixId" to action.fixId, "diagnosticId" to action.diagnosticId)
            is SourceEditAction.Extract -> buildMap {
                put("kind", "extract")
                put("declarationKind", action.kind.wireId)
                put("name", action.name)
                action.destination?.let { put("destination", destination(it)) }
            }
            is SourceEditAction.Inline -> mapOf("kind" to "inline", "symbolId" to action.symbolId, "usage" to action.usage.wireId)
            is SourceEditAction.Move -> mapOf("kind" to "move", "symbolId" to action.symbolId, "destination" to destination(action.destination))
            is SourceEditAction.GenerateMembers -> mapOf("kind" to "generateMembers",
                "typeSymbolId" to action.typeSymbolId, "memberIds" to action.memberIds)
            is SourceEditAction.AddImports -> buildMap {
                put("kind", "addImports")
                put("exportIds", action.exportIds)
                action.reviewedPreviewRevision?.let { put("reviewedPreviewRevision", it) }
            }
        }
    }

    private fun diagnostics(reply: JsonNode, documents: Map<URI, SdkEditorDocument>): List<Diagnostic> =
        reply.get("diagnostics")?.map { record ->
            val range = record.get("range")?.let { location ->
                val document = requireNotNull(documents[URI.create(location.sdkText("uri"))])
                document.span(location)
            }
            Diagnostic(record.sdkText("code"), record.sdkText("severity"), record.sdkText("message"), range, null, null)
        }.orEmpty()

    private fun changes(reply: JsonNode, documents: Map<URI, SdkEditorDocument>): List<SourceEdit> =
        reply.sdkRecords("files").toList().also { files ->
            require(files.map { it.sdkText("uri") }.distinct().size == files.size) { "Sarga repeated a file in its edit preview." }
        }.flatMap { record ->
            val uri = URI.create(record.sdkText("uri"))
            val document = requireNotNull(documents[uri]) { "Open the files in the SDK edit preview before applying changes." }
            document.verifyDocument(uri, record.sdkText("originalRevision"))
            record.sdkRecords("edits").map { edit ->
                SourceEdit(document.span(edit.required("range")), edit.sdkText("replacement"))
            }.sortedBy { it.span.range.start }.also { edits ->
                require(edits.zipWithNext().none { (first, next) -> first.span.range.end > next.span.range.start ||
                    first.span.range == next.span.range }) { "Sarga returned overlapping changes." }
            }
        }

    private companion object {
        val kinds = mapOf("rename" to "rename", "format" to "format", "completion.imports" to "addImport")
    }
}
