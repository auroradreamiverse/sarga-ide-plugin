package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoringClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.CallHierarchyIncomingCall
import org.eclipse.lsp4j.CallHierarchyItem
import org.eclipse.lsp4j.CallHierarchyOutgoingCall
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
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
            // The navigation page supplies the caller declaration. It does not carry invocation spans.
            item.toCall(document, source)?.let { CallHierarchyIncomingCall(it, emptyList()) }
        }

    fun outgoing(
        anchor: HierarchyAnchor,
        document: LspDocument,
        source: SourceSnapshot,
    ): List<CallHierarchyOutgoingCall> =
        expand(anchor, source, "callHierarchy", "callee").mapNotNull { item ->
            item.toCall(document, source)?.let { CallHierarchyOutgoingCall(it, emptyList()) }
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
                val page = authoring.navigate(query).value() ?: return@buildList
                if (revision != null && page.revision != revision) {
                    throw protocolError(
                        ResponseErrorCode.ContentModified,
                        "Open the hierarchy again for the current source revision.",
                    )
                }
                revision = page.revision
                addAll(page.items.filter { it.detail == relationship })
                cursor = page.next
                if (cursor != null && !visited.add(cursor)) break
            } while (cursor != null)
        }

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
            create(location, HierarchyAnchor(document.uri.toString(), document.version, source.target, id))
        }
    }
}

internal data class HierarchyAnchor(
    val uri: String?,
    val version: Int,
    val target: TargetRef?,
    val symbolId: String?,
)
