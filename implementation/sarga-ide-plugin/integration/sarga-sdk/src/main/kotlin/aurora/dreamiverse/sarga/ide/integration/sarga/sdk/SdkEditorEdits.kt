package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI

/** Requests edits from Sarga and only returns changes for snapshots supplied to that request. */
internal class SdkEditorEdits(
    private val channel: SdkConnection,
) {
    fun preview(query: SourceQuery): Result<EditPlan> =
        try {
            val kind = if (query.action == "completion.imports") "addImport" else query.action
            if (kind !in kinds) {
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
        val documents = sdkEditorDocuments(query.source, query.relatedDocuments)
        val primary = documents.getValue(query.source.uri)
        val selection = query.selection ?: query.offset?.let { Range(it, it) } ?: Range(0, query.source.text.length)
        val action = mapOf("kind" to kind) + actionFields(query, kind, documents)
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
                Result.success(plan(query, kind, reply.value, documents))
            }
        }
    }

    private fun plan(
        query: SourceQuery,
        kind: String,
        reply: JsonNode,
        documents: Map<URI, SdkEditorDocument>,
    ): EditPlan {
        val revision = reply.path("previewRevision").textValue()
        if (kind == "addImports" || kind == "organizeImports") {
            val reviewed = query.actionSelection?.reviewedPreviewRevision
            require(
                reviewed == null || revision == reviewed,
            ) { "The SDK returned a different reviewed import preview." }
        }
        return EditPlan(query.source.target, changes(reply, documents), previewDiagnostics(reply, documents), revision)
    }

    private fun actionFields(
        query: SourceQuery,
        kind: String,
        documents: Map<URI, SdkEditorDocument>,
    ): Map<String, Any> =
        when (kind) {
            "format" -> {
                emptyMap()
            }

            "organizeImports" -> {
                query.actionSelection
                    ?.reviewedPreviewRevision
                    ?.let { mapOf("reviewedPreviewRevision" to it) }
                    .orEmpty()
            }

            "rename", "addImport" -> {
                val replacement = query.text.requiredEditField("replacement")
                require(kind != "addImport" || replacement.lineSequence().count() == 1) {
                    "Select the multi-import action to review more than one import."
                }
                mapOf("replacement" to replacement)
            }

            else -> {
                val selection = requireNotNull(query.actionSelection) { "Select the SDK inputs for $kind." }
                selectedFields(kind, selection, documents)
            }
        }

    private fun selectedFields(
        kind: String,
        selection: EditorActionSelection,
        documents: Map<URI, SdkEditorDocument>,
    ): Map<String, Any> =
        when (kind) {
            "quickFix" -> {
                mapOf(
                    "fixId" to selection.fixId.requiredEditField("fixId"),
                    "diagnosticId" to selection.diagnosticId.requiredEditField("diagnosticId"),
                )
            }

            "extract" -> {
                mapOf(
                    "declarationKind" to selection.declarationKind.requiredEditField("declarationKind"),
                    "name" to selection.name.requiredEditField("name"),
                ) + listOfNotNull(selection.destination?.let { "destination" to destination(it, documents) })
            }

            "inline" -> {
                mapOf(
                    "symbolId" to selection.symbolId.requiredEditField("symbolId"),
                    "usage" to selection.usage.requiredEditField("usage"),
                )
            }

            "move" -> {
                mapOf(
                    "symbolId" to selection.symbolId.requiredEditField("symbolId"),
                    "destination" to destination(requireNotNull(selection.destination), documents),
                )
            }

            "generateMembers" -> {
                mapOf(
                    "typeSymbolId" to selection.typeSymbolId.requiredEditField("typeSymbolId"),
                    "memberIds" to selection.memberIds.requiredEditIds("memberIds"),
                )
            }

            "addImports" -> {
                mapOf("exportIds" to selection.exportIds.requiredEditIds("exportIds")) +
                    listOfNotNull(selection.reviewedPreviewRevision?.let { "reviewedPreviewRevision" to it })
            }

            else -> {
                error("Unsupported native edit selection: $kind.")
            }
        }

    private fun destination(
        span: SourceSpan,
        documents: Map<URI, SdkEditorDocument>,
    ): Map<String, Any> {
        val document = requireNotNull(documents[span.uri]) { "Open the reviewed edit destination document." }
        val revision =
            span.revision?.toString() ?: requireNotNull(span.contentDigest) {
                "Select the exact document revision for the edit destination."
            }
        document.verifyDocument(span.uri, revision)
        return document.wireRange(span.range)
    }

    private fun previewDiagnostics(
        reply: JsonNode,
        documents: Map<URI, SdkEditorDocument>,
    ): List<Diagnostic> {
        if (!reply.has("diagnostics")) return emptyList()
        return reply.sdkRecords("diagnostics").map { record ->
            val diagnostic = sdkIdeDiagnostic(record)
            val range = record.get("range")?.takeUnless(JsonNode::isNull) ?: return@map diagnostic
            val document =
                requireNotNull(documents[URI.create(range.sdkText("uri"))]) {
                    "Sarga returned an edit diagnostic for an unrelated document."
                }
            diagnostic.copy(authored = document.span(range))
        }
    }

    private fun String?.requiredEditField(name: String): String =
        requireNotNull(this?.takeUnless(String::isBlank)) { "Select the SDK value for $name." }

    private fun List<String>?.requiredEditIds(name: String): List<String> {
        val ids = this.orEmpty()
        require(ids.isNotEmpty() && ids.distinct().size == ids.size && ids.none(String::isBlank)) {
            "Choose distinct SDK identities for $name."
        }
        return ids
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
        val kinds =
            setOf(
                "rename",
                "format",
                "addImport",
                "quickFix",
                "extract",
                "inline",
                "move",
                "generateMembers",
                "addImports",
                "organizeImports",
            )
    }
}
