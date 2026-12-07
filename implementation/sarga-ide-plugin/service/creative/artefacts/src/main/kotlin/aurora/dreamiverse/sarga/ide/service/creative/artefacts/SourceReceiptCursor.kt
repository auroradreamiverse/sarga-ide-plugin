package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import java.security.MessageDigest
import java.util.HexFormat

/** Keeps the SDK's opaque cursor bound to the local source filter. */
internal class SourceReceiptCursor(
    query: ArtefactQuery,
) {
    private val prefix: String? =
        query.source?.let { source ->
            val scope = query.target.workspace
            val parts =
                listOf(
                    scope.id,
                    scope.root.toASCIIString(),
                    scope.revision,
                    query.target.module,
                    query.target.target,
                    query.target.graphFingerprint,
                    source.uri.toASCIIString(),
                    source.revision,
                    source.contentDigest,
                    source.range.start,
                    source.range.end,
                )
            val bytes = parts.joinToString("\u0000").toByteArray(Charsets.UTF_8)
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) + ":"
        }

    fun unwrap(cursor: String): String? =
        if (prefix == null) {
            cursor
        } else {
            cursor.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.takeUnless(String::isBlank)
        }

    fun wrap(cursor: String): String = prefix.orEmpty() + cursor
}
