package aurora.dreamiverse.sarga.ide.adapter.languageserver

import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CompletionOptions
import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions
import org.eclipse.lsp4j.DocumentFilter
import org.eclipse.lsp4j.FileSystemWatcher
import org.eclipse.lsp4j.Registration
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.SemanticTokensLegend
import org.eclipse.lsp4j.SemanticTokensWithRegistrationOptions
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.SignatureHelpOptions
import org.eclipse.lsp4j.TextDocumentClientCapabilities
import org.eclipse.lsp4j.Unregistration
import org.eclipse.lsp4j.UnregistrationParams
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.LanguageClient

/** Registers only editor-supported LSP methods whose data the current SDK advertises. */
internal class LspCapabilities(
    private val workspaces: SargaWorkspaceService,
    private val client: () -> LanguageClient?,
) {
    private val registered = mutableMapOf<String, Registration>()
    private var capabilities: ClientCapabilities? = null

    @Synchronized
    fun editor(capabilities: ClientCapabilities?) {
        this.capabilities = capabilities
    }

    @Synchronized
    fun refresh() {
        val remote = client() ?: return
        val editor = capabilities ?: return
        val desired = desired(editor).associateBy { it.method }
        val add = desired.values.filter { it.method !in registered }
        val remove = registered.values.filter { it.method !in desired }
        for (registration in add) registered[registration.method] = registration
        for (registration in remove) registered.remove(registration.method)
        if (remove.isNotEmpty()) {
            remote.unregisterCapability(UnregistrationParams(remove.map { Unregistration(it.id, it.method) }))
        }
        if (add.isNotEmpty()) {
            remote.registerCapability(RegistrationParams(add)).whenComplete { _, failure ->
                if (failure != null) {
                    synchronized(this) {
                        for (registration in add) registered.remove(registration.method, registration)
                    }
                }
            }
        }
    }

    private fun desired(editor: ClientCapabilities): List<Registration> =
        buildList {
            if (editor.workspace?.didChangeWatchedFiles?.dynamicRegistration == true) {
                add(workspaceFiles())
            }
            addAll(navigationMethods(editor))
            val doc = editor.textDocument ?: return@buildList
            val selector = listOf(DocumentFilter(null, "file", Either.forLeft("**/*.sarga")))
            if (doc.completion?.dynamicRegistration == true && workspaces.requires("editor.complete")) {
                add(
                    Registration(
                        "sarga-completion",
                        "textDocument/completion",
                        mapOf(
                            "documentSelector" to selector,
                            "resolveProvider" to true,
                            "triggerCharacters" to listOf("."),
                        ),
                    ),
                )
            }
            if (doc.semanticTokens?.dynamicRegistration == true && workspaces.requires("editor.analyze")) {
                val legend = SemanticTokensLegend(SargaTextDocumentService.tokenTypes, emptyList())
                add(
                    Registration(
                        "sarga-semantic-tokens",
                        "textDocument/semanticTokens",
                        SemanticTokensWithRegistrationOptions(legend, true).apply { documentSelector = selector },
                    ),
                )
            }
            val versioned = editor.workspace?.workspaceEdit?.documentChanges == true
            val features =
                mapOf(
                    "signatureHelp" to (doc.signatureHelp?.dynamicRegistration to "editor.describe"),
                    "hover" to (doc.hover?.dynamicRegistration to "editor.describe"),
                    "declaration" to (doc.declaration?.dynamicRegistration to "editor.navigate"),
                    "definition" to (doc.definition?.dynamicRegistration to "editor.navigate"),
                    "typeDefinition" to (doc.typeDefinition?.dynamicRegistration to "editor.navigate"),
                    "implementation" to (doc.implementation?.dynamicRegistration to "editor.navigate"),
                    "references" to (doc.references?.dynamicRegistration to "editor.navigate"),
                    "documentHighlight" to (doc.documentHighlight?.dynamicRegistration to "editor.navigate"),
                    "documentSymbol" to (doc.documentSymbol?.dynamicRegistration to "editor.analyze"),
                    "foldingRange" to (doc.foldingRange?.dynamicRegistration to "editor.analyze"),
                    "inlayHint" to (doc.inlayHint?.dynamicRegistration to "editor.analyze"),
                    "formatting" to (doc.formatting?.dynamicRegistration to "editor.edits.preview"),
                    "rangeFormatting" to (doc.rangeFormatting?.dynamicRegistration to "editor.edits.preview"),
                    "rename" to ((versioned && doc.rename?.dynamicRegistration == true) to "editor.edits.preview"),
                    "codeAction" to
                        ((versioned && doc.codeAction?.dynamicRegistration == true) to "editor.edits.preview"),
                )
            for ((name, feature) in features) {
                val (supported, sdkOperation) = feature
                val method = "textDocument/$name"
                if (supported == true && workspaces.requires(sdkOperation)) {
                    add(Registration("sarga-$name", method, featureOptions(name, selector, editor)))
                }
            }
        }

    private fun featureOptions(
        name: String,
        selector: List<DocumentFilter>,
        editor: ClientCapabilities,
    ): Map<String, Any> =
        buildMap {
            put("documentSelector", selector)
            if (name == "codeAction" && supportsOrganizeImportResolve(editor)) put("resolveProvider", true)
            if (name == "signatureHelp") put("triggerCharacters", listOf("(", ","))
        }

    private fun navigationMethods(editor: ClientCapabilities): List<Registration> {
        if (!workspaces.requires("editor.navigate")) return emptyList()
        val selector = listOf(DocumentFilter(null, "file", Either.forLeft("**/*.sarga")))
        val options = mapOf("documentSelector" to selector)
        return buildList {
            if (editor.workspace?.symbol?.dynamicRegistration == true) {
                add(Registration("sarga-workspace-symbols", "workspace/symbol", emptyMap<String, Any>()))
            }
            if (editor.textDocument?.typeHierarchy?.dynamicRegistration == true) {
                add(Registration("sarga-typeHierarchy", "textDocument/prepareTypeHierarchy", options))
            }
            if (editor.textDocument?.callHierarchy?.dynamicRegistration == true) {
                add(Registration("sarga-callHierarchy", "textDocument/prepareCallHierarchy", options))
            }
        }
    }

    private fun workspaceFiles(): Registration {
        val watches = WorkspaceDiscovery.watchPatterns.map { FileSystemWatcher(Either.forLeft(it)) }
        return Registration(
            "sarga-workspace-files",
            "workspace/didChangeWatchedFiles",
            DidChangeWatchedFilesRegistrationOptions(watches),
        )
    }
}

internal fun supportsOrganizeImportResolve(editor: ClientCapabilities?): Boolean =
    editor
        ?.textDocument
        ?.codeAction
        ?.resolveSupport
        ?.properties
        ?.contains("edit") == true

internal fun advertiseStaticAuthoring(
    server: ServerCapabilities,
    client: TextDocumentClientCapabilities?,
) {
    if (client == null) return
    if (client.completion?.dynamicRegistration == false) {
        server.completionProvider = CompletionOptions(true, listOf("."))
    }
    if (client.signatureHelp?.dynamicRegistration == false) {
        server.signatureHelpProvider = SignatureHelpOptions(listOf("(", ","))
    }
    if (client.semanticTokens?.dynamicRegistration == false) {
        val legend = SemanticTokensLegend(SargaTextDocumentService.tokenTypes, emptyList())
        server.semanticTokensProvider = SemanticTokensWithRegistrationOptions(legend, true)
    }
    if (client.inlayHint?.dynamicRegistration == false) server.setInlayHintProvider(true)
    if (client.formatting?.dynamicRegistration == false) server.setDocumentFormattingProvider(true)
    if (client.rangeFormatting?.dynamicRegistration == false) server.setDocumentRangeFormattingProvider(true)
    advertiseStaticNavigation(server, client)
}

private fun advertiseStaticNavigation(
    server: ServerCapabilities,
    client: TextDocumentClientCapabilities,
) {
    if (client.hover?.dynamicRegistration == false) server.setHoverProvider(true)
    if (client.declaration?.dynamicRegistration == false) server.setDeclarationProvider(true)
    if (client.definition?.dynamicRegistration == false) server.setDefinitionProvider(true)
    if (client.typeDefinition?.dynamicRegistration == false) server.setTypeDefinitionProvider(true)
    if (client.implementation?.dynamicRegistration == false) server.setImplementationProvider(true)
    if (client.references?.dynamicRegistration == false) server.setReferencesProvider(true)
    if (client.documentHighlight?.dynamicRegistration == false) server.setDocumentHighlightProvider(true)
    if (client.documentSymbol?.dynamicRegistration == false) server.setDocumentSymbolProvider(true)
    if (client.foldingRange?.dynamicRegistration == false) server.setFoldingRangeProvider(true)
}
