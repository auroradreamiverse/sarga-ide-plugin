package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.security.MessageDigest
import java.util.HexFormat

/** Checks a complete versioned edit before changing any document in one undoable command. */
internal class IntellijEditReview(
    private val project: Project,
    private val requests: IntellijRequests,
    private val client: LspClient,
) {
    suspend fun plan(
        edit: IntellijVersionedEdit,
        digests: Map<String, String> = emptyMap(),
    ): List<ReviewedDocument> =
        withContext(Dispatchers.EDT) {
            check(edit.changes.isNullOrEmpty()) { "Sarga returned an edit without document versions." }
            val files = mutableSetOf<VirtualFile>()
            edit.documentChanges.orEmpty().map { change ->
                val identity =
                    checkNotNull(change.textDocument) { "Sarga returned a change outside the reviewable documents." }
                val file = checkNotNull(client.descriptor.findFileByUri(identity.uri)) { STALE_SARGA_EDIT }
                val digest = digests[identity.uri]
                val documents = FileDocumentManager.getInstance()
                val cached = documents.getCachedDocument(file)
                val document = checkNotNull(cached ?: digest?.let { documents.getDocument(file) }) { STALE_SARGA_EDIT }
                val version = identity.version
                check(version != null || digest != null) { STALE_SARGA_EDIT }
                check(files.add(file) && current(file, document, version)) { STALE_SARGA_EDIT }
                check(digest == null || bufferDigest(document.text) == digest) { STALE_SARGA_EDIT }
                val replacements =
                    checkNotNull(change.edits).map { document.replacement(it) }.sortedBy(ReviewedReplacement::start)
                check(
                    replacements.zipWithNext().all { (left, right) ->
                        left.start < right.start &&
                            left.end <= right.start
                    },
                ) {
                    "Sarga returned overlapping text edits."
                }
                ReviewedDocument(file, document, version, document.modificationStamp, replacements)
            }
        }

    suspend fun approve(
        plan: List<ReviewedDocument>,
        label: String,
        issues: List<String> = emptyList(),
    ): Boolean =
        withContext(Dispatchers.EDT) {
            if (plan.none { it.replacements.isNotEmpty() }) {
                requests.inform("Sarga found no changes for $label.")
                return@withContext false
            }
            requests.requireTrust()
            val detail =
                plan.joinToString("\n\n") { entry ->
                    val changes =
                        entry.replacements.joinToString("\n") { change ->
                            "Line ${change.line + 1}\nBefore: ${change.original.ifEmpty { "(empty)" }}\n" +
                                "After: ${change.text.ifEmpty { "(remove)" }}"
                        }
                    "${entry.file.path}\n$changes"
                }
            val summary = (listOf(detail) + issues).joinToString("\n\n")
            Messages.showYesNoDialog(project, summary, "Apply Sarga $label", Messages.getQuestionIcon()) == Messages.YES
        }

    suspend fun apply(
        plan: List<ReviewedDocument>,
        label: String,
        validateSelection: () -> Unit,
    ) = withContext(Dispatchers.EDT) {
        validateSelection()
        requests.requireTrust()
        WriteCommandAction.writeCommandAction(project).withName("Sarga $label").run<RuntimeException> {
            check(
                plan.all { current(it.file, it.document, it.version) && it.document.modificationStamp == it.stamp },
            ) {
                STALE_SARGA_EDIT
            }
            check(
                plan.all { file ->
                    file.replacements.all { edit -> file.document.getRangeGuard(edit.start, edit.end) == null }
                },
            ) { "The reviewed edit touches a read-only range." }
            for (file in plan) {
                for (change in file.replacements.asReversed()) {
                    file.document.replaceString(change.start, change.end, change.text)
                }
            }
        }
    }

    private fun current(
        file: VirtualFile,
        document: Document,
        version: Int?,
    ): Boolean {
        val opened = FileEditorManager.getInstance(project).isFileOpen(file)
        val pinned = version == null || (opened && client.getDocumentVersion(document) == version)
        return file.isValid && file.fileType == SargaFileType && document.isWritable && pinned
    }

    private fun Document.replacement(edit: TextEdit): ReviewedReplacement {
        val start = offset(edit.range.start)
        val end = offset(edit.range.end)
        check(start <= end) { STALE_SARGA_EDIT }
        return ReviewedReplacement(
            start,
            end,
            edit.range.start.line,
            charsSequence.subSequence(start, end).toString(),
            edit.newText,
        )
    }

    private fun Document.offset(position: Position): Int {
        check(position.line in 0 until lineCount && position.character >= 0) { STALE_SARGA_EDIT }
        val start = getLineStartOffset(position.line)
        check(position.character <= getLineEndOffset(position.line) - start) { STALE_SARGA_EDIT }
        return start + position.character
    }
}

internal data class ReviewedDocument(
    val file: VirtualFile,
    val document: Document,
    val version: Int?,
    val stamp: Long,
    val replacements: List<ReviewedReplacement>,
)

internal data class ReviewedReplacement(
    val start: Int,
    val end: Int,
    val line: Int,
    val original: String,
    val text: String,
)

/** The exact text-only workspace edit shape published by the Sarga server. */
internal data class IntellijVersionedEdit(
    val documentChanges: List<IntellijDocumentEdit>?,
    val changes: Map<String, List<TextEdit>>?,
) {
    companion object {
        fun fromNative(edit: WorkspaceEdit): IntellijVersionedEdit {
            val documents =
                edit.documentChanges?.map { change ->
                    val text = checkNotNull(change.left) { "Sarga returned a change outside the reviewable documents." }
                    // The platform may return text edits directly or wrap them in an LSP union.
                    val raw: List<*> = text.edits
                    val edits =
                        raw.map { record ->
                            checkNotNull((if (record is Either<*, *>) record.left else record) as? TextEdit) {
                                "Sarga returned a change outside the reviewable text edits."
                            }
                        }
                    IntellijDocumentEdit(text.textDocument, edits)
                }
            return IntellijVersionedEdit(documents, edit.changes)
        }
    }
}

internal data class IntellijDocumentEdit(
    val textDocument: VersionedTextDocumentIdentifier?,
    val edits: List<TextEdit>?,
)

internal const val STALE_SARGA_EDIT =
    "The selected Sarga source changed. Open the action again to review the current edits."

private fun bufferDigest(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.replace("\r\n", "\n").toByteArray()))
