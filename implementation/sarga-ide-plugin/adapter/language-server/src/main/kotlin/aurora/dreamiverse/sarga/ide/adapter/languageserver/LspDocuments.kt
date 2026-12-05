package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range as SourceRange
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import java.net.URI

internal class LspDocuments {
    private val open = mutableMapOf<URI, LspDocument>()

    @Synchronized
    fun open(
        uri: URI,
        version: Int,
        text: String,
        sourceUri: URI = uri,
    ): LspDocument = LspDocument(uri, version, text, sourceUri).also { open[uri] = it }

    @Synchronized
    fun change(uri: URI, version: Int, changes: List<TextDocumentContentChangeEvent>): LspDocument? {
        val previous = open[uri] ?: return null
        if (version <= previous.version || changes.isEmpty()) return null
        var text = previous.text
        for (change in changes) {
            val selection = change.range
            text =
                if (selection == null) {
                    change.text
                } else {
                    val offsets = Utf16Positions(text).offsets(selection) ?: return null
                    text.replaceRange(offsets.start, offsets.end, change.text)
                }
        }
        return open(uri, version, text, previous.sourceUri)
    }

    @Synchronized
    fun get(uri: URI): LspDocument? = open[uri]

    @Synchronized
    fun forSource(
        uri: URI,
        current: LspDocument?,
    ): LspDocument? = current?.takeIf { it.sourceUri == uri } ?: open.values.singleOrNull { it.sourceUri == uri }

    @Synchronized
    fun close(uri: URI): LspDocument? = open.remove(uri)

    @Synchronized
    fun all(): List<LspDocument> = open.values.toList()
}

internal class LspDocument(
    val uri: URI,
    val version: Int,
    val text: String,
    val sourceUri: URI,
) {
    val positions = Utf16Positions(text)
}

internal class Utf16Positions(private val text: String) {
    private val lines = text.lineStarts()

    fun offset(position: Position): Int? {
        val start = lines.getOrNull(position.line) ?: return null
        val end = lineEnd(position.line)
        if (position.character !in 0..(end - start)) return null
        return (start + position.character).takeIf(::isBoundary)
    }

    fun offsets(range: Range): SourceRange? {
        val start = offset(range.start) ?: return null
        val end = offset(range.end) ?: return null
        return if (end >= start) SourceRange(start, end) else null
    }

    fun position(offset: Int): Position? {
        if (!isBoundary(offset)) return null
        val index = lines.binarySearch(offset)
        val line = if (index >= 0) index else -index - 2
        return if (offset > lineEnd(line)) null else Position(line, offset - lines[line])
    }

    fun range(range: SourceRange): Range? {
        val start = position(range.start) ?: return null
        val end = position(range.end) ?: return null
        return Range(start, end)
    }

    private fun isBoundary(offset: Int): Boolean =
        offset in 0..text.length && (offset == 0 || offset == text.length ||
            !(text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()))

    private fun lineEnd(line: Int): Int {
        val next = lines.getOrNull(line + 1) ?: return text.length
        return if (next >= 2 && text[next - 1] == '\n' && text[next - 2] == '\r') next - 2 else next - 1
    }

    private fun String.lineStarts(): List<Int> = buildList {
        add(0)
        this@lineStarts.forEachIndexed { index, char ->
            if (char == '\n' || char == '\r' && this@lineStarts.getOrNull(index + 1) != '\n') add(index + 1)
        }
    }
}
