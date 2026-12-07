package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoringClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either

/** Projects SDK edit proposals into versioned LSP edits for the active documents. */
internal class LspAuthoringEdits(
    private val authoring: AuthoringClientApi,
    private val mapping: LspSourceMapping,
) {
    var resolvesOrganizeImports: Boolean = false

    fun context(
        source: SourceSnapshot,
        document: LspDocument,
        range: Range,
    ): Result<AuthoringEditContext> =
        when (val analysed = authoring.editContext(SourceQuery(source, "editActions", null, range, null, null))) {
            is Result.Failure -> {
                analysed
            }

            is Result.Success -> {
                Result.success(
                    AuthoringEditContext(
                        analysed.value.diagnostics.filter { it.authored?.belongsTo(document, range) == true },
                        analysed.value.editCandidates.filter { it.source.belongsTo(document, range) },
                        authoring
                            .navigate(SourceQuery(source, "declaration", range.start, null, null, null))
                            .value()
                            ?.items
                            ?.firstOrNull(),
                    ),
                )
            }
        }

    fun preview(
        source: SourceSnapshot,
        document: LspDocument,
        request: AuthoringEditRequest,
    ): Result<AuthoringEditPreview> {
        val selection =
            SourceQuery(source, request.action, null, request.range, null, null, actionSelection = request.selection)
        return when (val result = authoring.edit(selection)) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val plan = result.value
                val edit =
                    mapping.workspaceEdit(plan.changes, document)
                        ?: return workspaceFailure(
                            "authoring.edit-stale",
                            "Review the edit again with current document versions.",
                        )
                Result.success(AuthoringEditPreview(edit, plan.previewRevision, plan.diagnostics))
            }
        }
    }

    fun actions(
        source: SourceSnapshot,
        document: LspDocument,
        range: Range,
        only: List<String>,
        organizeImports: Boolean,
    ): List<Either<Command, CodeAction>> {
        val query = SourceQuery(source, "editActions", null, range, null, null)
        val context = authoring.editContext(query).value()
        val proposals = context?.let { proposals(it, document, range) }.orEmpty()
        val edits = proposals.filter { acceptsKind(only, it.kind) }.mapNotNull { action(source, document, it) }
        return if (organizeImports && acceptsKind(only, CodeActionKind.SourceOrganizeImports)) {
            edits + listOfNotNull(organize(source, document))
        } else {
            edits
        }
    }

    fun resolveOrganize(
        source: SourceSnapshot,
        document: LspDocument,
        reviewedRevision: String,
    ): Result<AuthoringEditPreview> = preview(source, document, organizeRequest(document, reviewedRevision))

    private fun organize(
        source: SourceSnapshot,
        document: LspDocument,
    ): Either<Command, CodeAction>? {
        val preview = preview(source, document, organizeRequest(document)).value()
        val revision = preview?.revision?.takeIf(String::isNotBlank)
        if (revision == null ||
            preview.edit.documentChanges
                .orEmpty()
                .isEmpty()
        ) {
            return null
        }
        val action = CodeAction("Organize Sarga imports").apply { kind = CodeActionKind.SourceOrganizeImports }
        return if (resolvesOrganizeImports) {
            action.data = OrganizeImportsReview(document.uri.toString(), document.version, source.target, revision)
            Either.forRight(action)
        } else {
            resolveOrganize(source, document, revision).value()?.let { confirmed ->
                action.edit = confirmed.edit
                Either.forRight(action)
            }
        }
    }

    private fun organizeRequest(
        document: LspDocument,
        reviewedRevision: String? = null,
    ) = AuthoringEditRequest(
        document.uri.toString(),
        document.version,
        "organizeImports",
        Range(0, document.text.length),
        EditorActionSelection(reviewedPreviewRevision = reviewedRevision),
    )

    private fun acceptsKind(
        only: List<String>,
        kind: String,
    ): Boolean = only.isEmpty() || only.any { kind == it || kind.startsWith("$it.") }

    private fun proposals(
        analysis: AnalysisResult,
        document: LspDocument,
        selection: Range,
    ): List<Proposal> =
        buildList {
            for (record in analysis.diagnostics) {
                val id = record.diagnosticId
                val span = record.authored?.takeIf { it.belongsTo(document, selection) }
                if (id == null || span == null) continue
                for (fix in record.fixIds) {
                    add(
                        Proposal(
                            "Import symbol for Sarga diagnostic",
                            CodeActionKind.QuickFix,
                            AuthoringEditRequest(
                                document.uri.toString(),
                                document.version,
                                "quickFix",
                                span.range,
                                EditorActionSelection(fixId = fix, diagnosticId = id),
                            ),
                            mapping.diagnostic(record, document),
                        ),
                    )
                }
            }
            for (candidate in analysis.editCandidates) {
                if (candidate.kind != "generateMembers" || !candidate.source.belongsTo(document, selection)) continue
                add(
                    Proposal(
                        "Generate ${candidate.label}",
                        CodeActionKind.RefactorRewrite,
                        AuthoringEditRequest(
                            document.uri.toString(),
                            document.version,
                            candidate.kind,
                            candidate.source.range,
                            EditorActionSelection(typeSymbolId = candidate.symbolId, memberIds = listOf(candidate.id)),
                        ),
                    ),
                )
            }
        }

    private fun action(
        source: SourceSnapshot,
        document: LspDocument,
        proposal: Proposal,
    ): Either<Command, CodeAction>? {
        val preview =
            preview(source, document, proposal.request)
                .value()
                ?.takeIf {
                    it.edit.documentChanges
                        .orEmpty()
                        .isNotEmpty()
                } ?: return null
        return Either.forRight(
            CodeAction(proposal.title).apply {
                kind = proposal.kind
                diagnostics = listOfNotNull(proposal.diagnostic)
                edit = preview.edit
            },
        )
    }

    private fun SourceSpan.belongsTo(
        document: LspDocument,
        selection: Range,
    ): Boolean = uri == document.sourceUri && range.touches(selection) && mapping.authored(this, document) != null

    private fun Range.touches(other: Range): Boolean = start <= other.end && other.start <= end

    private data class Proposal(
        val title: String,
        val kind: String,
        val request: AuthoringEditRequest,
        val diagnostic: org.eclipse.lsp4j.Diagnostic? = null,
    )
}

internal data class OrganizeImportsReview(
    val uri: String?,
    val version: Int,
    val target: TargetRef?,
    val previewRevision: String?,
)
