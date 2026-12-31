package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.net.URI
import java.nio.file.Path

/** Resolves editor locations using the SDK's compiler and revision-pinned ranges. */
internal class SdkEditorNavigation(
    private val channel: SdkConnection,
) {
    fun navigate(query: SourceQuery): Result<Page<SourceMatch>> =
        try {
            val documents = sdkEditorDocuments(query.source, query.relatedDocuments).toMutableMap()
            query.savedSourceDigest?.let { digest ->
                val root = Path.of(query.source.target.workspace.root).toRealPath()
                documents[query.source.uri] = SdkEditorDocument.readSaved(root, query.source.uri, digest)
            }
            val primary = documents.getValue(query.source.uri)
            val description = descriptions[query.action]
            if (description != null) {
                describe(query, description, primary, documents)
            } else {
                search(query, primary, documents)
            }
        } catch (failure: IllegalArgumentException) {
            sdkFailure("sdk.editor-navigation", failure)
        } catch (failure: IOException) {
            sdkFailure("sdk.editor-navigation", failure)
        }

    private fun search(
        query: SourceQuery,
        primary: SdkEditorDocument,
        documents: Map<URI, SdkEditorDocument>,
    ): Result<Page<SourceMatch>> {
        val action =
            searches[query.action] ?: return sdkFailure("sdk.unsupported", "The SDK cannot perform ${query.action}.")
        val payload =
            buildMap {
                put("query", action)
                put("documents", documents.values.map(SdkEditorDocument::payload))
                query.cursor?.let { put("pageCursor", it) }
                query.symbolId?.let { put("symbolId", it) }
                query.offset?.let { put("cursor", primary.wireRange(Range(it, it))) }
                if (action == "symbols") query.text?.takeUnless(String::isBlank)?.let { put("search", it) }
            }
        return when (val reply = channel.editorRequest(query.source.target, "editor.navigate", payload)) {
            is Result.Failure -> reply
            is Result.Success -> Result.success(page(query, reply.value, documents))
        }
    }

    private fun page(
        query: SourceQuery,
        reply: JsonNode,
        documents: Map<URI, SdkEditorDocument>,
    ): Page<SourceMatch> {
        val root = Path.of(query.source.target.workspace.root).toRealPath()
        val sources = documents.toMutableMap()
        val entries =
            reply.sdkRecords("items").map { item ->
                val calls =
                    if (item.has("invocationRanges")) {
                        item.sdkRecords("invocationRanges").map { span(root, sources, it) }
                    } else {
                        emptyList()
                    }
                SourceMatch(
                    item.sdkText("name"),
                    item.sdkText("kind"),
                    span(root, sources, item.required("range")),
                    item.sdkText("relationship"),
                    item.sdkText("symbolId"),
                    invocationRanges = calls,
                )
            }
        val highlightsOnly = query.action == "documentHighlight"
        val matches = if (highlightsOnly) entries.filter { it.source.uri == query.source.uri } else entries
        return Page(matches, reply.get("nextCursor")?.textValue(), reply.sdkText("revision"))
    }

    private fun span(
        root: Path,
        documents: MutableMap<URI, SdkEditorDocument>,
        range: JsonNode,
    ): SourceSpan {
        val uri = URI.create(range.sdkText("uri"))
        val document = documents.getOrPut(uri) { SdkEditorDocument.readSaved(root, range) }
        return document.span(range)
    }

    private fun describe(
        query: SourceQuery,
        kind: String,
        source: SdkEditorDocument,
        documents: Map<URI, SdkEditorDocument>,
    ): Result<Page<SourceMatch>> {
        val offset = requireNotNull(query.offset) { "Choose a cursor for ${query.action}." }
        val payload =
            mapOf(
                "documents" to documents.values.map(SdkEditorDocument::payload),
                "kind" to kind,
                "cursor" to source.wireRange(Range(offset, offset)),
            )
        return when (val reply = channel.editorRequest(query.source.target, "editor.describe", payload)) {
            is Result.Failure -> {
                reply
            }

            is Result.Success -> {
                require(reply.value.sdkText("kind") == kind) { "The SDK returned a different symbol description." }
                val span = source.span(reply.value.required("range"))
                val symbols =
                    if (kind ==
                        "hover"
                    ) {
                        listOfNotNull(reply.value.get("selected")?.takeUnless(JsonNode::isNull))
                    } else {
                        reply.value.sdkRecords("overloads").toList()
                    }
                Result.success(
                    Page(
                        symbols.map {
                            val active = it.get("activeParameter")
                            SourceMatch(
                                it.sdkText("signature"),
                                kind,
                                span,
                                it.get("receiver")?.textValue(),
                                parameters = it.path("parameters").mapNotNull { parameter -> parameter.textValue() },
                                activeParameter = active?.takeIf(JsonNode::isIntegralNumber)?.intValue(),
                            )
                        },
                        null,
                        query.source.version.toString(),
                    ),
                )
            }
        }
    }

    private companion object {
        val descriptions = mapOf("hover" to "hover", "signatureHelp" to "signature")
        val searches =
            mapOf(
                "definition" to "declaration",
                "declaration" to "declaration",
                "typeDefinition" to "typeDeclaration",
                "implementation" to "implementations",
                "references" to "references",
                "documentHighlight" to "references",
                "workspaceSymbols" to "symbols",
                "symbols" to "symbols",
                "typeHierarchy" to "typeHierarchy",
                "callHierarchy" to "callHierarchy",
            )
    }
}
