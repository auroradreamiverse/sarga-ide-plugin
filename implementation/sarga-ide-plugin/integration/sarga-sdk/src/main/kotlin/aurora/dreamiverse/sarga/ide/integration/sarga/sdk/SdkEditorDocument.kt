package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Holds the exact text that corresponds to one native or editor document revision. */
internal class SdkEditorDocument(
    private val uri: URI,
    private val revision: String,
    private val text: String,
    private val version: Long?,
) {
    constructor(source: SourceSnapshot) : this(source.uri, source.version.toString(), source.text, source.version)

    private val lines = text.splitToSequence("\r\n", "\n", "\r").toList()
    private val lineStarts =
        buildList {
            add(0)
            for (index in text.indices) {
                val char = text[index]
                val loneCarriageReturn = char == '\r' && text.getOrNull(index + 1) != '\n'
                if (char == '\n' || loneCarriageReturn) add(index + 1)
            }
        }

    fun payload(): Map<String, String> = mapOf("uri" to uri.toASCIIString(), "revision" to revision, "text" to text)

    fun owns(record: JsonNode): Boolean = URI.create(record.sdkText("uri")) == uri

    fun verifyDocument(record: JsonNode) = verifyDocument(URI.create(record.sdkText("uri")), record.sdkText("revision"))

    fun verifyDocument(
        responseUri: URI,
        responseRevision: String,
    ) {
        require(responseUri == uri && responseRevision == revision) {
            "Sarga returned a different source URI or document version."
        }
    }

    fun span(record: JsonNode): SourceSpan {
        verifyDocument(record)
        return SourceSpan(
            uri,
            version,
            Range(offset(record.required("start")), offset(record.required("end"))),
            contentDigest = revision.takeIf { version == null },
        )
    }

    fun point(
        line: Int,
        column: Int,
    ): SourceSpan? {
        val width = lines.getOrNull(line)?.length ?: -1
        if (column !in 0..width) return null
        val offset = lineStarts[line] + column
        return if (isCharacterBoundary(offset)) {
            SourceSpan(uri, version, Range(offset, offset), contentDigest = revision.takeIf { version == null })
        } else {
            null
        }
    }

    fun wireRange(range: Range): Map<String, Any> =
        mapOf(
            "uri" to uri.toASCIIString(),
            "revision" to revision,
            "start" to position(range.start),
            "end" to position(range.end),
        )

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
        val offset = lineStarts[index] + column.intValue()
        require(isCharacterBoundary(offset)) { "Sarga returned a source position inside a UTF-16 surrogate pair." }
        return offset
    }

    private fun position(offset: Int): Map<String, Int> {
        require(offset in 0..text.length) { "Choose a source position within the current document." }
        require(isCharacterBoundary(offset)) { "Choose a source position outside a UTF-16 surrogate pair." }
        val boundary = lineStarts.binarySearch(offset)
        val line = if (boundary >= 0) boundary else -boundary - 2
        val column = offset - lineStarts[line]
        require(column <= lines[line].length) { "Choose a source position outside a line ending." }
        return mapOf("line" to line, "character" to column)
    }

    private fun isCharacterBoundary(offset: Int): Boolean =
        offset == 0 || offset == text.length || !(text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate())

    companion object {
        fun readSaved(
            root: Path,
            range: JsonNode,
        ): SdkEditorDocument = readSaved(root, URI.create(range.sdkText("uri")), range.sdkText("revision"))

        fun readSaved(
            root: Path,
            uri: URI,
            expectedDigest: String?,
        ): SdkEditorDocument {
            require(
                uri.scheme == "file" && uri.rawAuthority == null,
            ) { "Sarga did not return a local saved source URI." }
            val file = Path.of(uri).toRealPath()
            require(
                file.startsWith(root) && Files.isRegularFile(file),
            ) { "Choose a saved source in the active workspace." }
            val content = Files.readAllBytes(file)
            val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))
            require(expectedDigest == null || actual == expectedDigest) {
                "The saved location changed after Sarga resolved it."
            }
            return SdkEditorDocument(uri, actual, content.toString(Charsets.UTF_8), null)
        }
    }
}

internal fun sdkEditorDocuments(
    source: SourceSnapshot,
    peers: List<SourceSnapshot>,
): Map<URI, SdkEditorDocument> {
    val snapshots = (listOf(source) + peers).distinct()
    require(snapshots.all { it.target == source.target }) { "Open peer documents in the selected Sarga target." }
    val byUri = snapshots.associateBy { it.uri }
    require(byUri.size == snapshots.size) { "Supply one exact snapshot for each source document." }
    return byUri.mapValues { (_, snapshot) -> SdkEditorDocument(snapshot) }
}

internal fun JsonNode.sdkText(field: String): String =
    requireNotNull(required(field).textValue()) { "The Sarga SDK response requires text for $field." }

internal fun JsonNode.sdkRecords(field: String): JsonNode =
    required(field).also {
        require(it.isArray) { "The Sarga SDK response requires an array for $field." }
    }
