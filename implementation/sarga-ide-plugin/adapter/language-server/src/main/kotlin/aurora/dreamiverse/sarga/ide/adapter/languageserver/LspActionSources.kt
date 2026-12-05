package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Captures the exact open editor document or saved source selected in the project view. */
internal class LspActionSources(
    private val documents: LspDocuments,
    private val workspaces: SargaWorkspaceService,
) {
    fun resolve(selection: ActionContextSource): Result<ResolvedActionSource> {
        val selected = selection.uri?.let(documents::get)
        val range = selection.range
        return if (selected == null || range == null) {
            stale()
        } else if (selection.version == selected.version && selected.positions.range(range) != null) {
            val span = SourceSpan(workspaces.sourceUri(selected.uri), selected.version.toLong(), range)
            Result.success(ResolvedActionSource(selected, span, range))
        } else {
            stale()
        }
    }

    fun saved(path: Path): ResolvedActionSource? =
        try {
            if (Files.isRegularFile(path, NOFOLLOW_LINKS) && path == path.toRealPath()) {
                val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readAllBytes() }
                val text = bytes.decodeToString(throwOnInvalidSequence = true)
                val uri = path.toUri()
                val digest = sourceDigest(bytes)
                val span = SourceSpan(uri, null, Range(0, text.length), digest)
                ResolvedActionSource(LspDocument(uri, 0, text, uri), span, null)
            } else {
                null
            }
        } catch (_: IOException) {
            null
        }

    fun current(span: SourceSpan): ResolvedActionSource? =
        if (span.revision == null) {
            localPath(span.uri)?.let(::saved)?.takeIf { it.span == span }
        } else {
            val document = documents.forSource(span.uri, null)
            document
                ?.takeIf { it.version.toLong() == span.revision && it.positions.range(span.range) != null }
                ?.let { ResolvedActionSource(it, span, span.range) }
        }

    fun isCurrent(source: ResolvedActionSource): Boolean =
        if (source.span.contentDigest == null) {
            documents.get(source.document.uri) === source.document
        } else {
            saved(Path.of(source.span.uri))?.span == source.span
        }

    private fun stale(): Result.Failure =
        workspaceFailure("actions.source-stale", "Select a valid range in the current open source.")
}

internal data class ResolvedActionSource(
    val document: LspDocument,
    val span: SourceSpan,
    val selection: Range?,
) {
    fun contentFingerprint(): String = span.contentDigest ?: sourceDigest(document.text.encodeToByteArray())

    fun snapshot(target: TargetRef): SourceSnapshot =
        SourceSnapshot(target, span.uri, document.version.toLong(), document.text)

    fun pin(entry: SourceSpan): SourceSpan =
        if (span.contentDigest == null) entry else entry.copy(revision = null, contentDigest = span.contentDigest)
}

private fun sourceDigest(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
