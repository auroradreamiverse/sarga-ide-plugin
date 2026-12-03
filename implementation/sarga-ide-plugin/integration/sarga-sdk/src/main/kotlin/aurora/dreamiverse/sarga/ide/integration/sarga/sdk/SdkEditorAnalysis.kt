package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI

/** Projects the SDK's versioned UTF-16 annotations onto the exact editor snapshot. */
internal class SdkEditorAnalysis(
    private val session: SdkIdeSession,
) {
    fun analyse(source: SourceSnapshot): Result<AnalysisResult> {
        val document =
            mapOf(
                "uri" to source.uri.toASCIIString(),
                "revision" to source.version.toString(),
                "text" to source.text,
            )
        val payload =
            mapOf(
                "documents" to listOf(document),
                "documentUri" to document.getValue("uri"),
                "topics" to listOf("diagnostics", "classifications", "outline", "folds", "hints"),
            )
        return when (val reply = session.request(source.target, "editor.analyze", payload)) {
            is Result.Failure -> reply
            is Result.Success -> project(source, reply.value)
        }
    }

    private fun project(
        source: SourceSnapshot,
        reply: JsonNode,
    ): Result<AnalysisResult> =
        try {
            val document = requireNotNull(reply.records("documents").singleOrNull())
            val snapshot = Snapshot(source)
            snapshot.verifyDocument(document)
            val diagnostics =
                reply.records("diagnostics").map { item ->
                    val authored = item.get("range")?.let(snapshot::span)
                    Diagnostic(item.text("code"), item.text("severity"), item.text("message"), authored, null, null)
                }
            Result.success(
                AnalysisResult(
                    source,
                    diagnostics,
                    reply.records("classifications").map { item ->
                        val span = snapshot.span(item.required("range"))
                        SourceMatch(
                            source.text.substring(span.range.start, span.range.end),
                            item.text("kind"),
                            span,
                            null,
                        )
                    },
                    reply.records("folds").map { snapshot.span(it.required("range")).range },
                    reply.records("outline").map { item ->
                        SourceMatch(
                            item.text("name"),
                            item.text("kind"),
                            snapshot.span(item.required("selection")),
                            null,
                        )
                    },
                    reply.records("hints").map { item ->
                        SourceMatch(item.text("label"), "hint", snapshot.span(item.required("range")), null)
                    },
                ),
            )
        } catch (failure: IllegalArgumentException) {
            sdkFailure("sdk.editor-analysis", failure, "The SDK returned invalid analysis for this document version.")
        }

    private class Snapshot(
        private val source: SourceSnapshot,
    ) {
        private val lines = source.text.splitToSequence("\r\n", "\n", "\r").toList()
        private val lineStarts =
            buildList {
                add(0)
                for (index in source.text.indices) {
                    val char = source.text[index]
                    val loneCarriageReturn = char == '\r' && source.text.getOrNull(index + 1) != '\n'
                    if (char == '\n' || loneCarriageReturn) add(index + 1)
                }
            }

        fun verifyDocument(record: JsonNode) {
            require(
                URI.create(record.text("uri")) == source.uri && record.text("revision") == source.version.toString(),
            ) {
                "Sarga returned analysis for a different source URI or document version."
            }
        }

        fun span(record: JsonNode): SourceSpan {
            verifyDocument(record)
            return SourceSpan(
                source.uri,
                source.version,
                Range(offset(record.required("start")), offset(record.required("end"))),
            )
        }

        private fun offset(position: JsonNode): Int {
            val line = position.required("line")
            val column = position.required("character")
            require(
                line.isInt && column.isInt && line.intValue() in lines.indices,
            ) { "Sarga returned an invalid source position." }
            val index = line.intValue()
            require(
                column.intValue() in 0..lines[index].length,
            ) { "Sarga returned a source position beyond the end of its line." }
            return lineStarts[index] + column.intValue()
        }
    }

    private companion object {
        fun JsonNode.records(field: String): JsonNode =
            required(field).also {
                require(it.isArray) { "The Sarga analysis response requires an array for $field." }
            }

        fun JsonNode.text(field: String): String =
            requireNotNull(required(field).textValue()) { "The Sarga analysis response requires text for $field." }
    }
}
