package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoringClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem as SargaCompletion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range as SourceRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import com.google.gson.Gson
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DeclarationParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentHighlight
import org.eclipse.lsp4j.DocumentHighlightParams
import org.eclipse.lsp4j.DocumentRangeFormattingParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.FoldingRange
import org.eclipse.lsp4j.FoldingRangeRequestParams
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.ImplementationParams
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.SemanticTokens
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.SignatureInformation
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.TextDocumentPositionParams
import org.eclipse.lsp4j.TypeDefinitionParams
import org.eclipse.lsp4j.TypeHierarchyPrepareParams
import org.eclipse.lsp4j.TypeHierarchySubtypesParams
import org.eclipse.lsp4j.TypeHierarchySupertypesParams
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.eclipse.lsp4j.jsonrpc.CompletableFutures
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.TextDocumentService
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

@Suppress("TooManyFunctions") // Implements the LSP text-document protocol.
internal class SargaTextDocumentService(
    private val authoring: AuthoringClientApi,
    private val workspaces: SargaWorkspaceService,
    private val executor: Executor,
    private val client: () -> LanguageClient?,
) : TextDocumentService, AutoCloseable {
    private val documents = LspDocuments()
    val actionSources = LspActionSources(documents, workspaces)
    private val mapping = LspSourceMapping(documents)
    private val hierarchies = LspHierarchies(authoring, mapping)
    private val symbols = LspWorkspaceSymbols(authoring, workspaces, mapping, executor)
    val authoringEdits = LspAuthoringEdits(authoring, mapping)
    private val evaluations = ConcurrentHashMap<URI, Evaluation>()
    private val activeReads = LspReads()
    private val gson = Gson()

    @Volatile
    var snippets: Boolean = false

    @Volatile
    var versionedEdits: Boolean = false

    override fun didOpen(params: DidOpenTextDocumentParams) {
        val item = params.textDocument
        val resource = uri(item.uri) ?: return
        val path = localPath(resource) ?: return
        if (!path.fileName.toString().endsWith(".sarga") || item.version < 0) return
        clear(resource)
        refresh(documents.open(resource, item.version, item.text, workspaces.sourceUri(resource)))
    }

    override fun didChange(params: DidChangeTextDocumentParams) {
        val resource = uri(params.textDocument.uri) ?: return
        documents.change(resource, params.textDocument.version, params.contentChanges)?.let(::refresh)
    }

    override fun didClose(params: DidCloseTextDocumentParams) {
        val resource = uri(params.textDocument.uri) ?: return
        val document = documents.close(resource) ?: return
        activeReads.cancel(resource)
        clear(resource)
        publish(document, null)
    }

    override fun didSave(params: DidSaveTextDocumentParams) {
        val resource = uri(params.textDocument.uri) ?: return
        val document = documents.get(resource) ?: return
        clear(resource)
        refresh(document)
    }

    fun projectChanged(root: URI) {
        val folder = localPath(root) ?: return
        val affected =
            documents.all().filter { document ->
                val owner = workspaces.projectFor(document.uri)?.workspace?.root
                val evaluated = evaluations[document.uri]?.source
                owner == root || evaluated?.target?.workspace?.root == root ||
                    (owner == null && workspacePath(document.sourceUri)?.startsWith(folder) == true)
            }
        for (document in affected) {
            activeReads.cancel(document.uri)
            executor.execute {
                clear(document.uri)
                refreshCurrent(document)
            }
        }
    }

    private fun refresh(document: LspDocument) = executor.execute { refreshCurrent(document) }

    private fun refreshCurrent(document: LspDocument) {
        if (documents.get(document.uri) != document) return
        val selected = workspaces.targetFor(document.uri)
        if (selected == null || "source analysis" !in selected.capabilities.available) {
            if (documents.get(document.uri) == document) publish(document, null)
            return
        }
        val evaluation = evaluate(document) ?: return
        if (stillCurrent(document, evaluation.source)) publish(document, evaluation.result)
    }

    private fun publish(document: LspDocument, result: Result<AnalysisResult>?) {
        val diagnostics = when (result) {
            is Result.Success -> result.value.diagnostics
            is Result.Failure -> result.diagnostics
            null -> emptyList()
        }
        client()?.publishDiagnostics(PublishDiagnosticsParams(
            document.uri.toString(), diagnostics.mapNotNull { mapping.diagnostic(it, document) }, document.version,
        ))
    }

    override fun completion(params: CompletionParams): CompletableFuture<Either<List<CompletionItem>, CompletionList>> =
        request(params.textDocument.uri, Either.forLeft(emptyList())) { document, evaluation ->
            val offset = document.positions.offset(params.position) ?: return@request Either.forLeft(emptyList())
            val result = authoring.complete(evaluation.source, offset).value()
            val entries = result?.items.orEmpty().mapNotNull { completion(it, document, evaluation.source, offset) }
            Either.forRight(CompletionList(result == null || result.context.incomplete, entries))
        }

    override fun resolveCompletionItem(unresolved: CompletionItem): CompletableFuture<CompletionItem> {
        val identity = runCatching { gson.fromJson(gson.toJsonTree(unresolved.data), CompletionIdentity::class.java) }.getOrNull()
            ?: return CompletableFuture.completedFuture(unresolved)
        return request(identity.uri.toString(), unresolved) { document, evaluation ->
            if (document.version != identity.version || evaluation.source.target != identity.target) {
                throw protocolError(ResponseErrorCode.ContentModified, "Completion belongs to a prior document or target revision.")
            }
            val resolved = authoring.resolve(evaluation.source, identity.offset, identity.id).value()
            resolved?.let { completion(it, document, evaluation.source, identity.offset) } ?: unresolved
        }
    }

    private fun completion(entry: SargaCompletion, document: LspDocument, source: SourceSnapshot, offset: Int): CompletionItem? {
        val imports = if (entry.imports.isEmpty()) emptyList() else {
            val plan = authoring.edit(SourceQuery(source, "completion.imports", offset, null, entry.imports.joinToString("\n"), null)).value()
                ?: return null
            plan.changes
        }
        return mapping.completion(entry, document, source.target, offset, snippets, imports + entry.additionalEdits)
    }

    override fun hover(params: HoverParams): CompletableFuture<Hover?> =
        request(params.textDocument.uri, null) { document, evaluation ->
            val offset = document.positions.offset(params.position) ?: return@request null
            val item = matches(evaluation, "hover", offset).firstOrNull() ?: return@request null
            Hover(MarkupContent("plaintext", item.label), mapping.authored(item.source, document))
        }

    override fun signatureHelp(params: SignatureHelpParams): CompletableFuture<SignatureHelp?> =
        request(params.textDocument.uri, null) { document, evaluation ->
            val offset = document.positions.offset(params.position) ?: return@request null
            val entries = matches(evaluation, "signatureHelp", offset).map { item ->
                SignatureInformation(item.label).apply { item.detail?.let(::setDocumentation) }
            }
            SignatureHelp(entries, null, null).takeIf { entries.isNotEmpty() }
        }

    fun workspaceSymbols(params: WorkspaceSymbolParams) =
        symbols.search(params.query) { documents.all().mapNotNull { evaluate(it)?.source } }

    override fun definition(params: DefinitionParams) = navigate(params, "definition")

    override fun declaration(params: DeclarationParams) = navigate(params, "declaration")

    override fun typeDefinition(params: TypeDefinitionParams) = navigate(params, "typeDefinition")

    override fun implementation(params: ImplementationParams) = navigate(params, "implementation")

    private fun navigate(
        params: TextDocumentPositionParams,
        action: String,
    ): CompletableFuture<Either<List<Location>, List<LocationLink>>> =
        request(params.textDocument.uri, Either.forLeft(emptyList())) { document, evaluation ->
            val offset = document.positions.offset(params.position) ?: return@request Either.forLeft(emptyList())
            Either.forLeft(locations(document, evaluation, matches(evaluation, action, offset)))
        }

    override fun references(params: ReferenceParams): CompletableFuture<List<Location>> =
        request(params.textDocument.uri, emptyList()) { document, evaluation ->
            val offset = document.positions.offset(params.position) ?: return@request emptyList()
            val references = matches(evaluation, "references", offset)
            val declarations =
                if (params.context.isIncludeDeclaration) matches(evaluation, "declaration", offset) else emptyList()
            locations(document, evaluation, references + declarations).distinct()
        }

    override fun documentHighlight(params: DocumentHighlightParams): CompletableFuture<List<DocumentHighlight>> =
        request(params.textDocument.uri, emptyList()) { document, evaluation ->
            val offset = document.positions.offset(params.position) ?: return@request emptyList()
            matches(evaluation, "documentHighlight", offset).mapNotNull { match ->
                if (match.source.uri != document.sourceUri) return@mapNotNull null
                mapping.authored(match.source, document)?.let { DocumentHighlight(it) }
            }
        }

    override fun documentSymbol(params: DocumentSymbolParams): CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> =
        request(params.textDocument.uri, emptyList()) { document, evaluation ->
            evaluation.result.value()?.outline.orEmpty().mapNotNull { symbol ->
                if (symbol.source.uri != document.sourceUri) return@mapNotNull null
                val range = mapping.authored(symbol.source, document) ?: return@mapNotNull null
                val kind = symbolKinds[symbol.kind.lowercase()] ?: SymbolKind.Object
                Either.forRight(DocumentSymbol(symbol.label, kind, range, range, symbol.detail))
            }
        }

    override fun prepareTypeHierarchy(params: TypeHierarchyPrepareParams) =
        request(params.textDocument.uri, emptyList()) { document, evaluation ->
            if (workspaces.supports(evaluation.source.target, "editor.navigate")) {
                hierarchies.prepareType(document, evaluation.source, params.position)
            } else {
                emptyList()
            }
        }

    override fun typeHierarchySupertypes(params: TypeHierarchySupertypesParams) =
        hierarchy(params.item.data) { item, document, source -> hierarchies.types(item, document, source, "supertype") }

    override fun typeHierarchySubtypes(params: TypeHierarchySubtypesParams) =
        hierarchy(params.item.data) { item, document, source -> hierarchies.types(item, document, source, "subtype") }

    override fun prepareCallHierarchy(params: CallHierarchyPrepareParams) =
        request(params.textDocument.uri, emptyList()) { document, evaluation ->
            if (workspaces.supports(evaluation.source.target, "editor.navigate")) {
                hierarchies.prepareCall(document, evaluation.source, params.position)
            } else {
                emptyList()
            }
        }

    override fun callHierarchyIncomingCalls(params: CallHierarchyIncomingCallsParams) =
        hierarchy(params.item.data, hierarchies::incoming)

    override fun callHierarchyOutgoingCalls(params: CallHierarchyOutgoingCallsParams) =
        hierarchy(params.item.data, hierarchies::outgoing)

    private fun <T> hierarchy(
        data: Any?,
        expand: (HierarchyAnchor, LspDocument, SourceSnapshot) -> List<T>,
    ): CompletableFuture<List<T>> {
        val anchor = runCatching { gson.fromJson(gson.toJsonTree(data), HierarchyAnchor::class.java) }.getOrNull()
        val uri = anchor?.uri?.takeIf(String::isNotBlank) ?: return CompletableFuture.completedFuture(emptyList())
        return request(uri, emptyList()) { document, evaluation ->
            if (anchor.version != document.version || anchor.target != evaluation.source.target) {
                throw protocolError(
                    ResponseErrorCode.ContentModified,
                    "Open the hierarchy again for the current source revision.",
                )
            }
            if (workspaces.supports(evaluation.source.target, "editor.navigate")) {
                expand(anchor, document, evaluation.source)
            } else {
                emptyList()
            }
        }
    }

    override fun foldingRange(params: FoldingRangeRequestParams): CompletableFuture<List<FoldingRange>> =
        request(params.textDocument.uri, emptyList()) { document, evaluation ->
            evaluation.result.value()?.folds.orEmpty().mapNotNull { fold ->
                val bounds = document.positions.range(fold) ?: return@mapNotNull null
                FoldingRange(bounds.start.line, bounds.end.line).takeIf { bounds.start.line < bounds.end.line }
            }
        }

    override fun inlayHint(params: InlayHintParams): CompletableFuture<List<InlayHint>> =
        request(params.textDocument.uri, emptyList()) { document, evaluation ->
            val range = document.positions.offsets(params.range) ?: return@request emptyList()
            evaluation.result.value()?.hints.orEmpty().mapNotNull { hint ->
                if (hint.source.uri != document.sourceUri ||
                    hint.source.range.start !in range.start until range.end
                ) {
                    return@mapNotNull null
                }
                mapping.authored(hint.source, document)?.let { InlayHint(it.start, Either.forLeft(hint.label)) }
            }
        }

    override fun semanticTokensFull(params: SemanticTokensParams): CompletableFuture<SemanticTokens> =
        request(params.textDocument.uri, SemanticTokens(emptyList())) { document, evaluation ->
            mapping.semantic(evaluation.result.value()?.semanticTokens.orEmpty(), document, tokenTypes)
        }

    override fun rename(params: RenameParams): CompletableFuture<WorkspaceEdit?> =
        request(params.textDocument.uri, null) { document, evaluation ->
            val offset = document.positions.offset(params.position) ?: return@request null
            if (!versionedEdits) return@request null
            edit(
                evaluation,
                "rename",
                offset,
                null,
                params.newName,
            )?.let { mapping.workspaceEdit(it.changes, document) }
        }

    override fun formatting(params: DocumentFormattingParams): CompletableFuture<List<TextEdit>> =
        request(params.textDocument.uri, emptyList()) { document, evaluation ->
            val options = gson.toJson(params.options)
            val changes = edit(evaluation, "format", null, null, options)?.changes.orEmpty()
            changes.map { mapping.edit(it, document) ?: return@request emptyList() }
        }

    override fun rangeFormatting(params: DocumentRangeFormattingParams): CompletableFuture<List<TextEdit>> =
        request(params.textDocument.uri, emptyList()) { document, evaluation ->
            val range = document.positions.offsets(params.range) ?: return@request emptyList()
            if (range.start == range.end) return@request emptyList()
            val options = gson.toJson(params.options)
            val changes = edit(evaluation, "format", null, range, options)?.changes.orEmpty()
            changes.map { mapping.edit(it, document) ?: return@request emptyList() }
        }

    override fun codeAction(params: CodeActionParams): CompletableFuture<List<Either<Command, CodeAction>>> =
        request(params.textDocument.uri, emptyList()) { document, evaluation ->
            val range = document.positions.offsets(params.range) ?: return@request emptyList()
            if (!versionedEdits) return@request emptyList()
            val organize = workspaces.supports(evaluation.source.target, "editor.edits.preview.organizeImports")
            authoringEdits.actions(evaluation.source, document, range, params.context.only.orEmpty(), organize)
        }

    override fun resolveCodeAction(unresolved: CodeAction): CompletableFuture<CodeAction> {
        if (unresolved.kind != CodeActionKind.SourceOrganizeImports || unresolved.edit != null) {
            return CompletableFuture.completedFuture(unresolved)
        }
        val selection =
            runCatching {
                gson.fromJson(
                    gson.toJsonTree(unresolved.data),
                    OrganizeImportsReview::class.java,
                )
            }.getOrNull()
        val uri = selection?.uri?.takeIf(String::isNotBlank)
        val revision = selection?.previewRevision?.takeIf(String::isNotBlank)
        return if (uri == null || revision == null) {
            CompletableFuture.completedFuture(unresolved)
        } else {
            request(uri, unresolved) { document, evaluation ->
                val source = evaluation.source
                if (document.version != selection.version || source.target != selection.target ||
                    !workspaces.supports(source.target, "editor.edits.preview.organizeImports")
                ) {
                    throw protocolError(
                        ResponseErrorCode.ContentModified,
                        "Review Organize Imports again for the current document.",
                    )
                }
                when (val verified = authoringEdits.resolveOrganize(source, document, revision)) {
                    is Result.Success -> unresolved.apply { edit = verified.value.edit }

                    is Result.Failure -> throw protocolError(
                        ResponseErrorCode.ContentModified,
                        verified.diagnostics.joinToString("\n") { it.message },
                    )
                }
            }
        }
    }

    private fun matches(
        evaluation: Evaluation,
        action: String,
        offset: Int,
    ): List<SourceMatch> =
        authoring
            .navigate(SourceQuery(evaluation.source, action, offset, null, null, null))
            .value()
            ?.items
            .orEmpty()

    private fun locations(
        document: LspDocument,
        evaluation: Evaluation,
        matches: List<SourceMatch>,
    ): List<Location> =
        matches.mapNotNull { match ->
            mapping.location(match.source, evaluation.source.target.workspace.root, document)
        }

    private fun edit(
        evaluation: Evaluation,
        action: String,
        offset: Int?,
        range: SourceRange?,
        text: String?,
    ): EditPlan? = authoring.edit(SourceQuery(evaluation.source, action, offset, range, text, null)).value()

    fun <T> request(
        rawUri: String,
        empty: T,
        reader: (LspDocument, Evaluation) -> T,
    ): CompletableFuture<T> {
        val resource = uri(rawUri) ?: return CompletableFuture.completedFuture(empty)
        val future =
            CompletableFutures.computeAsync(executor) { cancelled ->
                val document = documents.get(resource) ?: return@computeAsync empty
                cancelled.checkCanceled()
                val evaluation = evaluate(document) ?: return@computeAsync empty
                cancelled.checkCanceled()
                val result = reader(document, evaluation)
                cancelled.checkCanceled()
                if (!stillCurrent(document, evaluation.source)) {
                    throw protocolError(ResponseErrorCode.ContentModified, "The selected source or project revision changed.")
                }
                result
            }
        return activeReads.track(resource, future)
    }

    private fun evaluate(document: LspDocument): Evaluation? {
        val target = workspaces.targetFor(document.uri)?.ref ?: return null
        val uri = workspaces.sourceUri(document.uri)
        val source = SourceSnapshot(target, uri, document.version.toLong(), document.text)
        return evaluations
            .compute(document.uri) { _, prior ->
                when {
                    documents.get(document.uri) != document -> {
                        prior
                    }

                    prior?.source == source -> {
                        prior
                    }

                    else -> {
                        if (prior != null && prior.source.target != target) authoring.close(prior.source)
                        Evaluation(source, authoring.update(source))
                    }
                }
            }?.takeIf { it.source == source }
    }

    private fun stillCurrent(document: LspDocument, source: SourceSnapshot): Boolean =
        documents.get(document.uri) == document && workspaces.targetFor(document.uri)?.ref == source.target

    private fun clear(uri: URI) {
        evaluations.computeIfPresent(uri) { _, previous ->
            authoring.close(previous.source)
            null
        }
    }

    override fun close() {
        activeReads.close()
        documents.all().forEach { document ->
            documents.close(document.uri)
            clear(document.uri)
        }
    }

    data class Evaluation(
        val source: SourceSnapshot,
        val result: Result<AnalysisResult>,
    )

    companion object {
        val tokenTypes = listOf("namespace", "type", "class", "enum", "interface", "struct", "typeParameter", "parameter",
            "variable", "property", "enumMember", "event", "function", "method", "macro", "keyword", "modifier",
            "comment", "string", "number", "regexp", "operator", "decorator")
        private val symbolKinds = SymbolKind.entries.associateBy { it.name.lowercase() }
    }
}

internal fun <T> Result<T>.value(): T? = (this as? Result.Success)?.value
