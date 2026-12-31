package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorEditCandidate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment

/** Enriches standard LSP code actions with typed previews for edits needing editor input. */
@JsonSegment("sarga")
internal class SargaAuthoringRequests(
    private val documents: SargaTextDocumentService,
) {
    @JsonRequest("authoring/editContext")
    fun context(request: AuthoringEditContextRequest) =
        documents.request(request.uri, missing<AuthoringEditContext>()) { document, evaluation ->
            if (request.version == document.version &&
                (request.target == null || request.target == evaluation.source.target)
            ) {
                reply(documents.authoringEdits.context(evaluation.source, document, request.range))
            } else {
                missing()
            }
        }

    @JsonRequest("authoring/editPreview")
    fun preview(request: AuthoringEditRequest) =
        documents.request(request.uri, missing<AuthoringEditPreview>()) { document, evaluation ->
            if (request.version == document.version && documents.versionedEdits &&
                (request.target == null || request.target == evaluation.source.target)
            ) {
                reply(documents.authoringEdits.preview(evaluation.source, document, request))
            } else {
                missing()
            }
        }

    @JsonRequest("authoring/formatModules")
    fun formatModules(request: FormatModulesRequest) = documents.formatModules(request)

    private fun <T> missing(): WorkflowReply<T> =
        reply(workspaceFailure("authoring.edit-stale", "Open the current document and review the edit again."))

    private fun <T> reply(result: Result<T>): WorkflowReply<T> =
        when (result) {
            is Result.Success -> WorkflowReply(result.value, emptyList())
            is Result.Failure -> WorkflowReply(null, result.diagnostics)
        }
}

internal data class AuthoringEditContextRequest(
    val uri: String,
    val version: Int,
    val range: Range,
    val target: TargetRef? = null,
)

internal data class AuthoringEditContext(
    val diagnostics: List<Diagnostic>,
    val candidates: List<EditorEditCandidate>,
    val symbol: SourceMatch?,
)

internal data class AuthoringEditRequest(
    val uri: String,
    val version: Int,
    val action: String,
    val range: Range,
    val selection: EditorActionSelection,
    val target: TargetRef? = null,
)

internal data class AuthoringEditPreview(
    val edit: WorkspaceEdit,
    val revision: String?,
    val diagnostics: List<Diagnostic>,
)
