package aurora.dreamiverse.sarga.ide.adapter.languageserver

import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions
import org.eclipse.lsp4j.DocumentFilter
import org.eclipse.lsp4j.FileSystemWatcher
import org.eclipse.lsp4j.Registration
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.SemanticTokensLegend
import org.eclipse.lsp4j.SemanticTokensWithRegistrationOptions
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
                if (failure != null) synchronized(this) {
                    for (registration in add) registered.remove(registration.method, registration)
                }
            }
        }
    }

    private fun desired(editor: ClientCapabilities): List<Registration> = buildList {
        if (editor.workspace?.didChangeWatchedFiles?.dynamicRegistration == true) {
            val paths = listOf("gradle.properties", "build.gradle", "build.gradle.kts", "settings.gradle",
                "settings.gradle.kts", "sarga.project.json")
            add(Registration("sarga-workspace-files", "workspace/didChangeWatchedFiles",
                DidChangeWatchedFilesRegistrationOptions(paths.map { FileSystemWatcher(Either.forLeft("**/$it")) })))
        }
        val doc = editor.textDocument ?: return@buildList
        val selector = listOf(DocumentFilter(null, "file", Either.forLeft("**/*.sarga")))
        if (doc.completion?.dynamicRegistration == true && workspaces.requires("textDocument/completion")) {
            add(Registration("sarga-completion", "textDocument/completion",
                mapOf("documentSelector" to selector, "resolveProvider" to true)))
        }
        if (doc.semanticTokens?.dynamicRegistration == true && workspaces.requires("textDocument/semanticTokens")) {
            val legend = SemanticTokensLegend(SargaTextDocumentService.tokenTypes, emptyList())
            add(Registration("sarga-semantic-tokens", "textDocument/semanticTokens",
                SemanticTokensWithRegistrationOptions(legend, true).apply { documentSelector = selector }))
        }
        if (doc.signatureHelp?.dynamicRegistration == true && workspaces.requires("textDocument/signatureHelp")) {
            add(Registration("sarga-signature-help", "textDocument/signatureHelp", mapOf("documentSelector" to selector)))
        }
        val versioned = editor.workspace?.workspaceEdit?.documentChanges == true
        val features = mapOf(
            "hover" to doc.hover?.dynamicRegistration,
            "declaration" to doc.declaration?.dynamicRegistration,
            "definition" to doc.definition?.dynamicRegistration,
            "typeDefinition" to doc.typeDefinition?.dynamicRegistration,
            "implementation" to doc.implementation?.dynamicRegistration,
            "references" to doc.references?.dynamicRegistration,
            "documentHighlight" to doc.documentHighlight?.dynamicRegistration,
            "documentSymbol" to doc.documentSymbol?.dynamicRegistration,
            "foldingRange" to doc.foldingRange?.dynamicRegistration,
            "inlayHint" to doc.inlayHint?.dynamicRegistration,
            "formatting" to doc.formatting?.dynamicRegistration,
            "rangeFormatting" to doc.rangeFormatting?.dynamicRegistration,
            "rename" to (versioned && doc.rename?.dynamicRegistration == true),
            "codeAction" to (versioned && doc.codeAction?.dynamicRegistration == true),
        )
        for ((name, supported) in features) {
            val method = "textDocument/$name"
            if (supported == true && workspaces.requires(method)) {
                add(Registration("sarga-$name", method, mapOf("documentSelector" to selector)))
            }
        }
    }
}
