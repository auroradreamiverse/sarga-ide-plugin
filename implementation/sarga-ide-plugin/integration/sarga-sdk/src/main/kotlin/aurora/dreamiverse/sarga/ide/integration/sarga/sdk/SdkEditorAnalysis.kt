package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEditCandidate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import com.fasterxml.jackson.databind.JsonNode

/** Projects the SDK's versioned UTF-16 annotations onto the exact editor snapshot. */
internal class SdkEditorAnalysis(
    private val channel: SdkConnection,
) {
    fun analyse(source: SourceSnapshot): Result<AnalysisResult> {
        val document = SdkEditorDocument(source).payload()
        val actionSupport = channel.editorRequest(source.target, "capabilities.list",
            mapOf("operationIds" to listOf("editor.edits.preview")))
        val actions = (actionSupport as? Result.Success)?.value?.get("items")?.singleOrNull()
            ?.get("features")?.get("actions")?.isArray == true
        val topics = listOf("diagnostics", "classifications", "outline", "folds", "hints")
        val payload =
            mapOf(
                "documents" to listOf(document),
                "documentUri" to document.getValue("uri"),
                "topics" to if (actions) topics + "editActions" else topics,
            )
        return when (val reply = channel.editorRequest(source.target, "editor.analyze", payload)) {
            is Result.Failure -> reply
            is Result.Success -> project(source, reply.value)
        }
    }

    private fun project(
        source: SourceSnapshot,
        reply: JsonNode,
    ): Result<AnalysisResult> =
        try {
            val snapshot = SdkEditorDocument(source)
            val document =
                requireNotNull(reply.sdkRecords("documents").singleOrNull(snapshot::owns)) {
                    "Sarga must return exactly one record for the analyzed document."
                }
            snapshot.verifyDocument(document)
            val diagnostics =
                reply.sdkRecords("diagnostics").mapNotNull { item ->
                    val range = item.get("range")?.takeUnless(JsonNode::isNull)
                    if (range != null && !snapshot.owns(range)) return@mapNotNull null
                    val authored = range?.let(snapshot::span)
                    Diagnostic(
                        item.sdkText("code"),
                        item.sdkText("severity"),
                        item.sdkText("message"),
                        authored,
                        null,
                        null,
                        item.get("diagnosticId")?.textValue(),
                        item.get("fixIds")?.map { requireNotNull(it.textValue()) }.orEmpty(),
                    )
                }
            Result.success(
                AnalysisResult(
                    source,
                    diagnostics,
                    reply.sdkRecords("classifications").map { item ->
                        val span = snapshot.span(item.required("range"))
                        SourceMatch(
                            source.text.substring(span.range.start, span.range.end),
                            item.sdkText("kind"),
                            span,
                            null,
                        )
                    },
                    reply.sdkRecords("folds").map { snapshot.span(it.required("range")).range },
                    reply.sdkRecords("outline").map { item ->
                        SourceMatch(
                            item.sdkText("name"),
                            item.sdkText("kind"),
                            snapshot.span(item.required("selection")),
                            null,
                        )
                    },
                    reply.sdkRecords("hints").map { item ->
                        SourceMatch(item.sdkText("label"), "hint", snapshot.span(item.required("range")), null)
                    },
                    reply.get("editCandidates")?.map { candidate ->
                        SourceEditCandidate(candidate.sdkText("kind"), candidate.sdkText("id"), candidate.sdkText("label"),
                            snapshot.span(candidate.required("range")), candidate.sdkText("symbolId"))
                    }.orEmpty(),
                ),
            )
        } catch (failure: IllegalArgumentException) {
            sdkFailure("sdk.editor-analysis", failure, "The SDK returned invalid analysis for this document version.")
        }
}
