package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import org.eclipse.lsp4j.debug.InitializeRequestArguments
import org.eclipse.lsp4j.debug.Source
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal class DapSourceFiles(root: URI, initialize: InitializeRequestArguments) {
    private val workspace = Path.of(root).toRealPath()
    private val lineBase = if (initialize.linesStartAt1 == false) 0 else 1
    private val columnBase = if (initialize.columnsStartAt1 == false) 0 else 1
    private val uriPaths = initialize.pathFormat == "uri"

    fun breakpointSource(source: Source): DapSavedSource? = runCatching {
        val path = if (uriPaths) Path.of(URI.create(source.path)) else Path.of(source.path)
        if (!path.isAbsolute) return null
        val file = path.toRealPath()
        if (!file.startsWith(workspace) || !Files.isRegularFile(file)) return null
        DapSavedSource(file.toUri(), Files.readAllBytes(file), lineBase, columnBase)
    }.getOrNull()

    fun changedSinceReview(
        file: DapSavedSource,
        reviewed: SourceSpan?,
    ): Boolean =
        reviewed != null && sameSavedSource(reviewed.uri, file.uri) && reviewed.contentDigest != file.fingerprint

    private fun sameSavedSource(
        first: URI,
        second: URI,
    ): Boolean = first == second || runCatching { Path.of(first).toRealPath() == Path.of(second) }.getOrDefault(false)

    fun coordinates(span: SourceSpan): DapSourceCoordinates? =
        runCatching {
            if (span.uri.scheme != "file") return null
            val file = Path.of(span.uri).toRealPath()
            if (!Files.isRegularFile(file)) return null
            val saved = DapSavedSource(span.uri, Files.readAllBytes(file), lineBase, columnBase)
            if (span.contentDigest != null && span.contentDigest != saved.fingerprint) return null
            val from = saved.position(span.range.start) ?: return null
            val to = saved.position(span.range.end) ?: return null
            val source =
                Source().apply {
                    name = file.fileName.toString()
                    path = if (uriPaths) span.uri.toString() else file.toString()
                }
            DapSourceCoordinates(source, from, to)
        }.getOrNull()
}

internal class DapSavedSource(
    val uri: URI,
    bytes: ByteArray,
    private val lineBase: Int,
    private val columnBase: Int,
) {
    val fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private val text = bytes.toString(Charsets.UTF_8)
    private val lines = buildList {
        add(0)
        text.forEachIndexed { index, char ->
            if (char == '\n' || char == '\r' && text.getOrNull(index + 1) != '\n') add(index + 1)
        }
    }

    fun span(line: Int, column: Int?): SourceSpan? {
        if (line < lineBase || column != null && column < columnBase) return null
        val row = line - lineBase
        val start = lines.getOrNull(row) ?: return null
        val relative = column?.minus(columnBase) ?: 0
        if (relative > lineEnd(row) - start) return null
        val offset = start + relative
        return if (validOffset(offset)) SourceSpan(uri, null, Range(offset, offset), fingerprint) else null
    }

    fun position(offset: Int): DapPosition? {
        if (!validOffset(offset)) return null
        val index = lines.binarySearch(offset)
        val row = if (index >= 0) index else -index - 2
        if (offset > lineEnd(row)) return null
        return DapPosition(row + lineBase, offset - lines[row] + columnBase)
    }

    private fun lineEnd(row: Int): Int {
        val next = lines.getOrNull(row + 1) ?: return text.length
        return if (next >= 2 && text[next - 1] == '\n' && text[next - 2] == '\r') next - 2 else next - 1
    }

    private fun validOffset(offset: Int): Boolean =
        offset in 0..text.length && (offset == 0 || offset == text.length ||
            !(text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()))
}

internal data class DapPosition(val line: Int, val column: Int)

internal data class DapSourceCoordinates(val source: Source, val from: DapPosition, val to: DapPosition)
