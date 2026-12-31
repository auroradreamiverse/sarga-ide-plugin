package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem as SargaCompletion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic as SargaDiagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range as SourceRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.InsertTextFormat
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SemanticTokens
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat

internal class LspSourceMapping(
    private val documents: LspDocuments,
) {
    fun authored(
        span: SourceSpan,
        current: LspDocument? = null,
    ): Range? =
        documents
            .forSource(span.uri, current)
            ?.takeIf { span.revision == it.version.toLong() }
            ?.positions
            ?.range(span.range)

    fun location(
        span: SourceSpan,
        root: URI,
        current: LspDocument? = null,
    ): Location? {
        val open = documents.forSource(span.uri, current)
        val positions =
            when {
                open != null -> open.positions.takeIf { span.revision == open.version.toLong() }
                span.revision != null -> null
                else -> savedPositions(span, root)
            }
        return positions?.range(span.range)?.let { Location((open?.uri ?: span.uri).toString(), it) }
    }

    private fun savedPositions(
        span: SourceSpan,
        root: URI,
    ): Utf16Positions? {
        val boundary = localPath(root)
        val path = localPath(span.uri)
        if (boundary == null || path == null) return null
        return runCatching {
            val resolved = path.toRealPath()
            if (!resolved.startsWith(boundary) || !Files.isRegularFile(resolved)) return@runCatching null
            val content = Files.readAllBytes(resolved)
            if (span.contentDigest != null && savedDigest(content) != span.contentDigest) return@runCatching null
            val decoded = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content))
            Utf16Positions(decoded.toString())
        }.getOrNull()
    }

    private fun savedDigest(content: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))

    fun diagnostic(diagnostic: SargaDiagnostic, current: LspDocument): Diagnostic? {
        val source = diagnostic.authored
        val range =
            when {
                source == null -> Range(Position(0, 0), Position(0, 0))
                source.uri == current.sourceUri -> authored(source, current)
                else -> null
            } ?: return null
        val severity = when (diagnostic.severity.lowercase()) {
            "error" -> DiagnosticSeverity.Error
            "warning" -> DiagnosticSeverity.Warning
            "hint" -> DiagnosticSeverity.Hint
            else -> DiagnosticSeverity.Information
        }
        return Diagnostic(range, diagnostic.message, severity, "Sarga", diagnostic.code)
    }

    fun workspaceEdit(
        changes: List<SourceEdit>,
        current: LspDocument? = null,
    ): WorkspaceEdit? {
        val edits =
            changes.groupBy { it.span.uri }.map { (uri, values) ->
                val source = documents.forSource(uri, current)
                val replacements = values.mapNotNull { change -> source?.let { edit(change, it) } }
                if (source == null || replacements.size != values.size) return null
                val version = VersionedTextDocumentIdentifier(source.uri.toString(), source.version)
                Either.forLeft<TextDocumentEdit, org.eclipse.lsp4j.ResourceOperation>(
                    TextDocumentEdit(version, replacements.map { Either.forLeft(it) }),
                )
            }
        return WorkspaceEdit(edits)
    }

    fun edit(
        change: SourceEdit,
        current: LspDocument,
    ): TextEdit? {
        if (change.span.uri != current.sourceUri || change.span.revision != current.version.toLong()) return null
        return current.positions.range(change.span.range)?.let { TextEdit(it, change.replacement) }
    }

    fun completion(
        entry: SargaCompletion,
        document: LspDocument,
        target: TargetRef,
        offset: Int,
        snippets: Boolean,
        imports: List<SourceEdit>,
    ): CompletionItem? {
        val change = entry.edit?.let { edit(it, document) ?: return null }
        val plain = change?.newText ?: entry.insertion
        val tabstops = if (snippets && plain == entry.insertion) snippet(entry) else null
        val content = tabstops ?: plain
        val importEdits = imports.map { edit(it, document) ?: return null }
        val insertionRange = entry.edit?.span?.range
        if (imports.any { edit ->
                val range = edit.span.range
                if (insertionRange == null) offset in range.start..range.end
                else range.start < insertionRange.end && range.end > insertionRange.start ||
                    range.start == insertionRange.start
            }
        ) return null
        return CompletionItem(entry.label).apply {
            detail = entry.signature
            entry.doc?.let { setDocumentation(MarkupContent("plaintext", it)) }
            insertTextFormat = if (tabstops == null) InsertTextFormat.PlainText else InsertTextFormat.Snippet
            if (change == null) insertText = content else textEdit = Either.forLeft(TextEdit(change.range, content))
            if (importEdits.isNotEmpty()) additionalTextEdits = importEdits
            data = CompletionIdentity(document.uri, document.version, target, offset, entry.id)
        }
    }

    fun semantic(matches: List<SourceMatch>, current: LspDocument, types: List<String>): SemanticTokens {
        var previousLine = 0
        var previousCharacter = 0
        var previousEnd = 0
        val data = mutableListOf<Int>()
        val sorted = matches.filter { it.source.uri == current.sourceUri }.sortedBy { it.source.range.start }
        for (match in sorted) {
            val type = types.indexOf(declaredRoleToken(match.kind))
            val range = authored(match.source, current) ?: continue
            val start = range.start
            val end = range.end
            if (type < 0 || start.line != end.line || start.character >= end.character ||
                start.line == previousLine && start.character < previousEnd
            ) continue
            val deltaLine = start.line - previousLine
            val deltaStart = if (deltaLine == 0) start.character - previousCharacter else start.character
            data.addAll(listOf(deltaLine, deltaStart, end.character - start.character, type, 0))
            previousLine = start.line
            previousCharacter = start.character
            previousEnd = end.character
        }
        return SemanticTokens(current.version.toString(), data)
    }

    private fun snippet(entry: SargaCompletion): String? {
        if (entry.placeholders.isEmpty()) return null
        return buildString {
            var cursor = 0
            for ((index, range) in entry.placeholders.sortedBy { it.start }.withIndex()) {
                if (range.start < cursor || range.end > entry.insertion.length) return null
                append(escapeSnippet(entry.insertion.substring(cursor, range.start)))
                append("$").append('{').append(index + 1).append(':')
                append(escapeSnippet(entry.insertion.substring(range.start, range.end))).append('}')
                cursor = range.end
            }
            append(escapeSnippet(entry.insertion.substring(cursor)))
        }
    }

    private fun escapeSnippet(text: String): String =
        text.replace("\\", "\\\\").replace("$", "\\$").replace("}", "\\}")
}

internal data class CompletionIdentity(val uri: URI, val version: Int, val target: TargetRef, val offset: Int, val id: String)

internal fun declaredRoleToken(kind: String): String =
    when (kind) {
        "sarga.component" -> "class"
        "sarga.assembly" -> "struct"
        "sarga.pipeline" -> "namespace"
        else -> kind
    }

internal fun LspSourceMapping.outline(
    symbol: SourceMatch,
    current: LspDocument,
    kind: SymbolKind,
): DocumentSymbol? {
    val name = symbol.source
    val selection = name.takeIf { it.uri == current.sourceUri }?.let { authored(it, current) } ?: return null
    val extent =
        symbol.declaration
            ?.takeIf { it.uri == name.uri && it.range.start <= name.range.start && it.range.end >= name.range.end }
            ?.let { authored(it, current) } ?: selection
    return DocumentSymbol(symbol.label, kind, extent, selection, symbol.detail)
}

internal fun sourceRangeEdits(
    mapping: LspSourceMapping,
    document: LspDocument,
    selection: SourceRange,
    changes: List<SourceEdit>,
): List<TextEdit> =
    changes.map { change ->
        val range = change.span.range
        if (range.start < selection.start || range.end > selection.end) return emptyList()
        mapping.edit(change, document) ?: return emptyList()
    }
