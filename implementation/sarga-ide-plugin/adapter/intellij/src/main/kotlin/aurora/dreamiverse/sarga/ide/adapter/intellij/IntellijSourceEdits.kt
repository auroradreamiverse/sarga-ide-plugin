package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorEditCandidate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.PrepareRenameParams
import org.eclipse.lsp4j.RenameParams
import java.net.URI
import java.nio.file.Path

/** Reuses server edit planning while keeping review and application in the native editor. */
internal class IntellijSourceEdits(
    private val project: Project,
    private val requests: IntellijRequests,
) {
    private val sourceActions get() = project.service<IntellijSourceActions>()

    suspend fun run(
        action: IntellijSourceAction,
        anchor: IntellijActionAnchor,
        source: IntellijSourceEditor,
        target: TargetRef,
    ) {
        val client = requests.client()
        val subject =
            withContext(Dispatchers.EDT) {
                sourceActions.currentSource(anchor)
                IntellijSourceSelection(
                    URI(client.getDocumentIdentifier(source.file).uri),
                    client.getDocumentVersion(source.editor.document),
                    source.range,
                )
            }
        val review = IntellijEditReview(project, requests, client)
        if (action == IntellijSourceAction.RENAME) {
            rename(anchor, source, client, review)
            return
        }
        val input =
            editSelection(action, IntellijEditSubject(subject.uri, subject.version, subject.range, target), client)
                ?: return
        val draft =
            withContext(Dispatchers.EDT) {
                sourceActions.currentSource(anchor)
                val range =
                    if (action == IntellijSourceAction.ORGANIZE_IMPORTS) {
                        Range(0, source.editor.document.textLength)
                    } else {
                        subject.range
                    }
                IntellijEditRequest(subject.uri, subject.version, range, target, checkNotNull(action.sdkAction), input)
            }
        val label =
            when (action) {
                IntellijSourceAction.ORGANIZE_IMPORTS -> "Organize Imports"
                IntellijSourceAction.GENERATE_MEMBERS -> "Generate Members"
                else -> action.name.lowercase().replaceFirstChar(Char::uppercase)
            }
        val preview = preview(draft)
        val plan = review.plan(preview.edit)
        if (!review.approve(plan, label)) return
        val revision =
            if (action == IntellijSourceAction.ORGANIZE_IMPORTS) {
                checkNotNull(preview.revision?.takeIf(String::isNotBlank)) { STALE_SARGA_EDIT }
            } else {
                null
            }
        val confirmed =
            preview(
                if (revision == null) draft else draft.copy(selection = input.copy(reviewedPreviewRevision = revision)),
            )
        check(confirmed == preview) { STALE_SARGA_EDIT }
        review.apply(plan, label) { sourceActions.currentSource(anchor) }
    }

    private suspend fun rename(
        anchor: IntellijActionAnchor,
        source: IntellijSourceEditor,
        client: LspClient,
        review: IntellijEditReview,
    ) {
        val position =
            withContext(Dispatchers.EDT) {
                sourceActions.currentSource(anchor)
                source.position(source.caret)
            }
        val identifier = client.getDocumentIdentifier(source.file)
        val admission =
            client.sendRequest {
                it.textDocumentService.prepareRename(
                    PrepareRenameParams(identifier, position),
                )
            }
        checkNotNull(admission) { "Select a renameable Sarga declaration." }
        val name =
            requests
                .text("Rename Sarga Symbol", "New declaration name", admission.second?.placeholder)
                ?.trim()
                ?.takeIf(String::isNotEmpty) ?: return
        val request = RenameParams(identifier, position, name)
        withContext(Dispatchers.EDT) { sourceActions.currentSource(anchor) }
        val edit =
            checkNotNull(renameEdit(client, request)) {
                "Sarga could not rename the declaration at this source position."
            }
        val plan = review.plan(edit)
        if (!review.approve(plan, "Rename")) return
        check(edit == renameEdit(client, request)) { STALE_SARGA_EDIT }
        review.apply(plan, "Rename") { sourceActions.currentSource(anchor) }
    }

    private suspend fun renameEdit(
        client: LspClient,
        request: RenameParams,
    ): IntellijVersionedEdit? =
        client.sendRequest { it.textDocumentService.rename(request) }?.let(IntellijVersionedEdit::fromNative)

    private suspend fun preview(request: IntellijEditRequest): IntellijEditPreview =
        requests.query<IntellijEditPreview>(request, SargaWorkflowServer::authoringEditPreview).also { result ->
            val errors = result.diagnostics.filter { it.severity.equals("error", ignoreCase = true) }
            check(errors.isEmpty()) { errors.joinToString("\n", transform = Diagnostic::description) }
        }

    private suspend fun editSelection(
        action: IntellijSourceAction,
        subject: IntellijEditSubject,
        client: LspClient,
    ): EditorActionSelection? {
        if (action == IntellijSourceAction.ORGANIZE_IMPORTS) return EditorActionSelection()
        if (action == IntellijSourceAction.EXTRACT) {
            val kind =
                requests.choose("Extract Sarga Declaration", listOf("variable", "function")) {
                    it.replaceFirstChar(Char::uppercase)
                } ?: return null
            val name =
                requests
                    .text("Extract Sarga Declaration", "New $kind name")
                    ?.trim()
                    ?.takeIf(String::isNotEmpty) ?: return null
            return EditorActionSelection(declarationKind = kind, name = name)
        }
        val context = requests.query<IntellijEditContext>(subject, SargaWorkflowServer::authoringEditContext)
        if (action == IntellijSourceAction.GENERATE_MEMBERS) {
            val candidates = context.candidates.filter { it.kind == "generateMembers" }
            check(candidates.isNotEmpty()) { "Sarga found no members to generate at the selection." }
            val chosen = requests.chooseMultiple("Generate Sarga Members", candidates, EditorEditCandidate::label)
            if (chosen.isEmpty()) return null
            val type = chosen.map(EditorEditCandidate::symbolId).distinct().singleOrNull()
            checkNotNull(type) { "Select members of one Sarga type." }
            return EditorActionSelection(typeSymbolId = type, memberIds = chosen.map(EditorEditCandidate::id))
        }
        val symbol = checkNotNull(context.symbol?.symbolId) { "Select a Sarga symbol for this action." }
        return when (action) {
            IntellijSourceAction.INLINE -> {
                val usage =
                    requests.choose("Inline Sarga Symbol", listOf("selected", "allInScope")) {
                        if (it == "selected") "Selected use" else "All uses in scope"
                    } ?: return null
                EditorActionSelection(symbolId = symbol, usage = usage)
            }

            IntellijSourceAction.MOVE -> {
                val destination = moveDestination(subject.target, client) ?: return null
                EditorActionSelection(symbolId = symbol, destination = destination)
            }

            else -> {
                error("The selected Sarga source action has no input binding.")
            }
        }
    }

    private suspend fun moveDestination(
        target: TargetRef,
        client: LspClient,
    ): SourceSpan? {
        val snapshot = requests.read { it.currentProject(target.workspace) }
        val owner = checkNotNull(snapshot.targets.singleOrNull { it.ref == target }) { STALE_SARGA_EDIT }
        val roots = owner.sources.mapNotNull { runCatching { Path.of(it).normalize() }.getOrNull() }
        val files =
            withContext(Dispatchers.EDT) {
                FileEditorManager.getInstance(project).openFiles.filter { file ->
                    val path = file.localPathOrNull()
                    file.fileType == SargaFileType && path != null &&
                        roots.any { root -> path != root && path.startsWith(root) }
                }
            }
        check(files.isNotEmpty()) { "Open a destination file in the selected Sarga target." }
        val file = requests.choose("Move Sarga Declaration", files, VirtualFile::getPath) ?: return null
        return withContext(Dispatchers.EDT) {
            val document = checkNotNull(FileDocumentManager.getInstance().getCachedDocument(file)) { STALE_SARGA_EDIT }
            check(FileEditorManager.getInstance(project).isFileOpen(file)) { STALE_SARGA_EDIT }
            val end = document.textLength
            SourceSpan(
                URI(client.getDocumentIdentifier(file).uri),
                client.getDocumentVersion(document).toLong(),
                Range(end, end),
            )
        }
    }
}

private data class IntellijEditSubject(
    val uri: URI,
    val version: Int,
    val range: Range,
    val target: TargetRef,
)

private data class IntellijEditRequest(
    val uri: URI,
    val version: Int,
    val range: Range,
    val target: TargetRef,
    val action: String,
    val selection: EditorActionSelection,
)

private data class IntellijEditContext(
    val candidates: List<EditorEditCandidate>,
    val symbol: SourceMatch?,
)

private data class IntellijEditPreview(
    val edit: IntellijVersionedEdit,
    val revision: String?,
    val diagnostics: List<Diagnostic>,
)
