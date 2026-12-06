package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoringClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.CallHierarchyIncomingCall
import org.eclipse.lsp4j.CallHierarchyItem
import org.eclipse.lsp4j.CallHierarchyOutgoingCall
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TypeHierarchyItem
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode

/** Carries compiler symbol identities through native LSP hierarchy requests. */
internal class LspHierarchies(
    private val authoring: AuthoringClientApi,
    private val mapping: LspSourceMapping,
) {
    fun prepareType(
        document: LspDocument,
        source: SourceSnapshot,
        position: Position,
    ): List<TypeHierarchyItem> =
        prepare(document, source, position, "typeDefinition").mapNotNull { it.toType(document, source) }

    fun prepareCall(
        document: LspDocument,
        source: SourceSnapshot,
        position: Position,
    ): List<CallHierarchyItem> =
        prepare(document, source, position, "declaration")
            .filter { it.kind == "callable" }
            .mapNotNull { it.toCall(document, source) }

    fun types(
        anchor: HierarchyAnchor,
        document: LspDocument,
        source: SourceSnapshot,
        direction: String,
    ): List<TypeHierarchyItem> =
        expand(anchor, source, "typeHierarchy", direction).mapNotNull { it.toType(document, source) }

    fun incoming(
        anchor: HierarchyAnchor,
        document: LspDocument,
        source: SourceSnapshot,
    ): List<CallHierarchyIncomingCall> =
        expand(anchor, source, "callHierarchy", "caller").mapNotNull { item ->
            item.toCall(document, source)?.let { caller ->
                CallHierarchyIncomingCall(caller, invocations(item, item.source, document, source))
            }
        }

    fun outgoing(
        anchor: HierarchyAnchor,
        document: LspDocument,
        source: SourceSnapshot,
    ): List<CallHierarchyOutgoingCall> =
        expand(anchor, source, "callHierarchy", "callee").mapNotNull { item ->
            item.toCall(document, source)?.let { callee ->
                CallHierarchyOutgoingCall(callee, invocations(item, anchor.declaration, document, source))
            }
        }

    private fun invocations(
        item: SourceMatch,
        caller: SourceSpan?,
        document: LspDocument,
        source: SourceSnapshot,
    ): List<Range> =
        item.invocationRanges.map { span ->
            val sameRevision =
                caller?.uri == span.uri && caller.revision == span.revision &&
                    caller.contentDigest == span.contentDigest
            val location = mapping.location(span, source.target.workspace.root, document)
            if (!sameRevision || location == null) {
                throw protocolError(
                    ResponseErrorCode.ContentModified,
                    "Open the call hierarchy again for the current caller.",
                )
            }
            location.range
        }

    private fun prepare(
        document: LspDocument,
        source: SourceSnapshot,
        position: Position,
        action: String,
    ): List<SourceMatch> {
        val offset = document.positions.offset(position) ?: return emptyList()
        return authoring
            .navigate(SourceQuery(source, action, offset, null, null, null))
            .value()
            ?.items
            .orEmpty()
    }

    private fun expand(
        anchor: HierarchyAnchor,
        source: SourceSnapshot,
        action: String,
        relationship: String,
    ): List<SourceMatch> =
        buildList {
            val symbol = anchor.symbolId?.takeIf(String::isNotBlank) ?: return@buildList
            val visited = mutableSetOf<String>()
            var cursor: String? = null
            var revision: String? = null
            do {
                val query = SourceQuery(source, action, null, null, null, cursor, symbolId = symbol)
                val page = authoring.navigate(query).value()
                if (page == null) {
                    if (cursor != null) throw stalePage()
                    return@buildList
                }
                if (revision != null && page.revision != revision) throw stalePage()
                revision = page.revision
                addAll(page.items.filter { it.detail == relationship })
                cursor = page.next
                if (cursor != null && (cursor.isBlank() || !visited.add(cursor))) throw stalePage()
            } while (cursor != null)
        }

    private fun stalePage() =
        protocolError(ResponseErrorCode.ContentModified, "Open the hierarchy again for the current source revision.")

    private fun SourceMatch.toType(
        document: LspDocument,
        source: SourceSnapshot,
    ): TypeHierarchyItem? =
        item(document, source) { location, anchor ->
            TypeHierarchyItem(label, sdkSymbolKind(kind), location.uri, location.range, location.range).apply {
                data =
                    anchor
            }
        }

    private fun SourceMatch.toCall(
        document: LspDocument,
        source: SourceSnapshot,
    ): CallHierarchyItem? =
        item(document, source) { location, anchor ->
            CallHierarchyItem(label, sdkSymbolKind(kind), location.uri, location.range, location.range).apply {
                data =
                    anchor
            }
        }

    private fun <T> SourceMatch.item(
        document: LspDocument,
        source: SourceSnapshot,
        create: (Location, HierarchyAnchor) -> T,
    ): T? {
        val id = symbolId ?: return null
        return mapping.location(this.source, source.target.workspace.root, document)?.let { location ->
            create(location, HierarchyAnchor(document.uri.toString(), document.version, source.target, id, this.source))
        }
    }
}

internal data class HierarchyAnchor(
    val uri: String?,
    val version: Int,
    val target: TargetRef?,
    val symbolId: String?,
    val declaration: SourceSpan? = null,
)
