package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceInventoryChange
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.ServerInfo
import org.eclipse.lsp4j.TextDocumentSyncKind
import org.eclipse.lsp4j.TextDocumentSyncOptions
import org.eclipse.lsp4j.WorkspaceFoldersOptions
import org.eclipse.lsp4j.WorkspaceServerCapabilities
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageClientAware
import org.eclipse.lsp4j.services.LanguageServer
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal interface SargaProtocolClient : LanguageClient {
    @JsonNotification("sarga/projectChanged")
    fun projectChanged(change: ProjectChange)

    @JsonNotification("sarga/inventoryChanged")
    fun inventoryChanged(change: WorkspaceInventoryChange)
}

internal class SargaLanguageServer(
    private val clients: SargaClientComposition,
    private val executor: Executor,
    private val terminate: (Int) -> Unit,
) : LanguageServer, LanguageClientAware, AutoCloseable {
    @Volatile
    private var editor: SargaProtocolClient? = null
    private val initializing = AtomicBoolean()
    private val ready = AtomicBoolean()
    private val closed = AtomicBoolean()
    private var initialRoots = emptyList<URI>()
    private val pending = ConcurrentHashMap<URI, ProjectChange>()
    private val workspaces =
        SargaWorkspaceService(clients.project, executor, ::onProjectChanged, ::workspaceSymbols) { change ->
            if (ready.get() && !closed.get()) editor?.inventoryChanged(change)
        }
    private val documents =
        SargaTextDocumentService(clients.authoring, workspaces, executor) { editor.takeUnless { closed.get() } }
    private val operations = WorkflowOperations(executor, { editor }, ready::get)
    private val features = LspCapabilities(workspaces) { editor }
    private val actionContext =
        WorkspaceActionContext(
            workspaces,
            documents.actionSources,
            WorkspaceActionCatalogue(ExecutionActionChoices(workspaces, clients), clients.presentation),
            EvidenceActionChoices(clients),
            WorkflowActionContext(workspaces, operations, clients),
        )
    private val sourceLineage = SourceLineageReader(workspaces, documents.actionSources, clients)
    val workflows = SargaWorkflowRequests(clients, workspaces, operations, actionContext, sourceLineage)
    val mediaReviews = SargaMediaReviewRequests(clients, workspaces, operations)
    val testBuilds = SargaTestBuildRequests(clients, workspaces, operations)
    val delivery = SargaDeliveryRequests(clients, workspaces, operations)
    val authoring = SargaAuthoringRequests(documents)

    override fun connect(client: LanguageClient) {
        editor = client as SargaProtocolClient
    }

    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> {
        if (!initializing.compareAndSet(false, true) || closed.get()) {
            return CompletableFuture.failedFuture(protocolError(ResponseErrorCode.InvalidRequest, "The session is already initialized or closed."))
        }
        val capabilities = params.capabilities
        features.editor(capabilities)
        documents.authoringEdits.resolvesOrganizeImports = supportsOrganizeImportResolve(capabilities)
        documents.snippets = capabilities?.textDocument?.completion?.completionItem?.snippetSupport == true
        documents.versionedEdits = capabilities?.workspace?.workspaceEdit?.documentChanges == true
        val folders = params.workspaceFolders?.mapNotNull { uri(it.uri) }.orEmpty()
        initialRoots = folders.ifEmpty { listOfNotNull(uri(params.rootUri)) }
        val server = ServerCapabilities().apply {
            positionEncoding = "utf-16"
            setTextDocumentSync(TextDocumentSyncOptions().apply {
                openClose = true
                change = TextDocumentSyncKind.Incremental
                setSave(true)
            })
            workspace = WorkspaceServerCapabilities(WorkspaceFoldersOptions().apply {
                supported = true
                setChangeNotifications(true)
            })
            experimental = mapOf("sargaWorkflowVersion" to 1, "catalogues" to clients.catalogues.mapKeys { it.key.id }
                .mapValues { (_, result) -> when (result) {
                    is Result.Success -> result.value.fingerprint
                    is Result.Failure -> result.diagnostics
                } })
        }
        advertiseStaticAuthoring(server, capabilities?.textDocument)
        // A non-dynamic client negotiates these methods during the handshake. Requests
        // still check the SDK's capabilities after project discovery.
        if (capabilities?.workspace?.symbol?.dynamicRegistration == false) server.setWorkspaceSymbolProvider(true)
        if (capabilities?.textDocument?.typeHierarchy?.dynamicRegistration == false) server.setTypeHierarchyProvider(true)
        if (capabilities?.textDocument?.callHierarchy?.dynamicRegistration == false) server.setCallHierarchyProvider(true)
        return CompletableFuture.completedFuture(InitializeResult(server, ServerInfo("Sarga")))
    }

    override fun initialized(params: InitializedParams) {
        if (!initializing.get() || closed.get() || !ready.compareAndSet(false, true)) return
        for ((root, change) in pending.entries) {
            if (pending.remove(root, change)) editor?.projectChanged(change)
        }
        workspaces.discoverInBackground(initialRoots)
        features.refresh()
    }

    private fun workspaceSymbols(params: WorkspaceSymbolParams): CompletableFuture<WorkspaceSymbols> =
        documents.workspaceSymbols(params)

    override fun getTextDocumentService() = documents

    override fun getWorkspaceService() = workspaces

    override fun shutdown(): CompletableFuture<Any?> {
        close()
        return CompletableFuture.completedFuture(null)
    }

    override fun exit() {
        val status = if (closed.get()) 0 else 1
        close()
        terminate(status)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        operations.close()
        try {
            // End SDK requests before clearing document evaluations that may be waiting on them.
            workspaces.close()
        } finally {
            documents.close()
            pending.clear()
        }
    }

    private fun onProjectChanged(change: ProjectChange) {
        if (closed.get()) return
        if (change.project == null && change.presentation == null) operations.cancelWorkspace(change.root)
        documents.projectChanged(change.root)
        if (ready.get()) {
            editor?.projectChanged(change)
            executor.execute {
                if (!closed.get()) features.refresh()
            }
        } else {
            pending[change.root] = change
        }
    }
}
