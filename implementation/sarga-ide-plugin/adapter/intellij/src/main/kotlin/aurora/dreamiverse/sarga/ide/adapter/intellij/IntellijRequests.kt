package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogBuilder
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.util.progress.ProgressReporter
import com.intellij.platform.util.progress.reportProgressScope
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import javax.swing.ListSelectionModel

@Service(Service.Level.PROJECT)
internal class IntellijRequests(private val project: Project, private val scope: CoroutineScope) {
    private val observers = ConcurrentHashMap<String, (SargaProgress) -> Unit>()

    fun progress(token: String, payload: Any): Boolean {
        val observer = observers[token] ?: return false
        runCatching { observer(decode(wireJson.toJsonTree(payload))) }.onFailure {
            logger.warn("Cannot present Sarga operation progress", it)
        }
        return true
    }

    fun launchOperation(block: suspend () -> Unit) = scope.async { block() }

    fun action(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (problem: Exception) {
                logger.warn("Sarga action failed", problem)
                withContext(Dispatchers.EDT) {
                    if (!project.isDisposed) Messages.showErrorDialog(project, problem.message ?: "Sarga action failed.", "Sarga")
                }
            }
        }
    }

    suspend fun <T> read(send: (SargaWorkflowServer) -> CompletableFuture<SargaReply<T>>): T =
        value(client().sendRequest { server -> send(server as SargaWorkflowServer) })

    suspend fun actionSource(file: VirtualFile, source: IntellijActionSource): IntellijSourceSelection {
        val client = client()
        return IntellijSourceSelection(
            URI(client.getDocumentIdentifier(file).uri),
            client.getDocumentVersion(source.document),
            source.range,
        )
    }

    suspend fun actionContext(selection: IntellijActionSelection): IntellijActionContext =
        query(selection, SargaWorkflowServer::actionContext)

    suspend fun projectStoryboards(query: IntellijProjectViewQuery): IntellijProjectViewPage<StoryboardView> =
        query(query, SargaWorkflowServer::projectStoryboards)

    suspend fun projectResults(query: IntellijProjectViewQuery): IntellijProjectViewPage<ArtefactView> =
        query(query, SargaWorkflowServer::projectResults)

    suspend inline fun <reified T> query(input: Any, crossinline send: SargaWorkflowServer.(JsonElement) -> CompletableFuture<JsonObject>): T =
        read { remote -> remote.send(wireJson.toJsonTree(input)).thenApply { decode<SargaReply<T>>(it) } }

    suspend inline fun <reified T> run(
        title: String,
        input: Any,
        noinline observe: (SargaProgress) -> Unit = {},
        crossinline send: SargaWorkflowServer.(JsonElement) -> CompletableFuture<JsonObject>,
    ): T = value(decode<SargaReply<T>>(execute(title, input, observe) { remote, payload -> remote.send(payload) }))

    suspend fun execute(
        title: String,
        input: Any,
        observe: (SargaProgress) -> Unit,
        send: (SargaWorkflowServer, JsonElement) -> CompletableFuture<JsonObject>,
    ): JsonObject = withBackgroundProgress(project, title) {
        reportProgressScope(PROGRESS_STEPS) { report ->
            val updates = Channel<SargaProgress>(Channel.CONFLATED)
            val progressJob = launch { report.show(updates) }
            val token = UUID.randomUUID().toString()
            val started = CompletableFuture<CompletableFuture<JsonObject>>()
            observers[token] = { progress ->
                updates.trySend(progress)
                for (event in progress.diagnostics) logger.info("${event.code}: ${event.message}")
                observe(progress)
            }
            try {
                val payload = wireJson.toJsonTree(WorkflowInput(input, token))
                // Obtain the native server proxy before awaiting the long-running result.
                client().sendNotification { server ->
                    if (!started.isCancelled) {
                        runCatching { send(server as SargaWorkflowServer, payload) }.fold(
                            { future -> if (!started.complete(future)) future.cancel(true) },
                            { problem -> started.completeExceptionally(problem) },
                        )
                    }
                }
                withTimeout(12_000) { started.await() }.await()
            } catch (cancelled: CancellationException) {
                if (started.isDone && !started.isCompletedExceptionally) started.getNow(null)?.cancel(true)
                throw cancelled
            } finally {
                observers.remove(token)
                progressJob.cancel()
                updates.cancel()
                if (!started.isDone) started.cancel(true)
            }
        }
    }

    suspend fun review(workspace: WorkspaceRef, action: String, fingerprint: String, detail: String): ActionGrant? =
        withContext(Dispatchers.EDT) {
            requireTrust()
            val approved = Messages.showYesNoDialog(project, detail, "Approve Sarga Action", Messages.getQuestionIcon())
            if (approved != Messages.YES) return@withContext null
            requireTrust()
            ActionGrant(workspace, action, true, fingerprint, UUID.randomUUID().toString())
        }

    suspend fun text(title: String, prompt: String, initial: String? = null): String? =
        withContext(Dispatchers.EDT) {
            Messages.showInputDialog(project, prompt, title, Messages.getQuestionIcon(), initial, null)
        }

    suspend fun inform(message: String) =
        withContext(Dispatchers.EDT) {
            Messages.showInfoMessage(project, message, "Sarga")
        }

    suspend fun <T> choose(title: String, values: List<T>, label: (T) -> String): T? =
        choose(title, values, ListSelectionModel.SINGLE_SELECTION, label).singleOrNull()

    suspend fun <T> chooseMultiple(title: String, values: List<T>, label: (T) -> String): List<T> =
        choose(title, values, ListSelectionModel.MULTIPLE_INTERVAL_SELECTION, label)

    private suspend fun <T> choose(title: String, values: List<T>, mode: Int, label: (T) -> String): List<T> =
        withContext(Dispatchers.EDT) {
            if (values.isEmpty()) {
                Messages.showInfoMessage(project, "Sarga returned no eligible selections.", title)
                return@withContext emptyList()
            }
            val list = JBList(values.map(label)).apply {
                selectionMode = mode
                if (mode == ListSelectionModel.SINGLE_SELECTION) selectedIndex = 0
                visibleRowCount = minOf(values.size, 12)
            }
            val dialog = DialogBuilder(project)
            dialog.setTitle(title)
            dialog.setCenterPanel(JBScrollPane(list))
            dialog.setPreferredFocusComponent(list)
            if (dialog.showAndGet()) list.selectedIndices.map { values[it] } else emptyList()
        }

    fun requireTrust() = check(TrustedProjects.isProjectTrusted(project)) {
        "Trust the IntelliJ project before applying files or running a Sarga action."
    }

    fun <T> value(reply: SargaReply<T>?): T {
        checkNotNull(reply) { "The Sarga language server did not return a result." }
        if (reply.phase == OperationPhase.CANCELLED) throw CancellationException("Sarga operation cancelled.")
        for (diagnostic in reply.diagnostics) logger.info("${diagnostic.code}: ${diagnostic.message}")
        return reply.value ?: error(
            reply.diagnostics
                .joinToString("\n") { "${it.code}: ${it.message}" }
                .ifBlank { "Sarga did not report a result." },
        )
    }

    private suspend fun client(): LspClient {
        val manager = LspClientManager.getInstance(project)
        val provider = IntellijSourceFeatures::class.java
        manager.ensureClientStarted(provider, project.service<IntellijAdapter>().descriptor())
        return checkNotNull(withTimeoutOrNull(12_000) {
            var client = manager.getClients(provider).firstOrNull { it.initializeResult != null }
            while (client == null) {
                delay(100)
                client = manager.getClients(provider).firstOrNull { it.initializeResult != null }
            }
            client
        }) { "The Sarga language server could not start. Check the IntelliJ Language Services log." }
    }

    private companion object {
        val logger = Logger.getInstance(IntellijRequests::class.java)
    }
}

private const val PROGRESS_STEPS = 100

private suspend fun ProgressReporter.show(updates: Channel<SargaProgress>) {
    var completed = 0
    var selected = updates.receiveCatching().getOrNull()
    while (selected != null) {
        val stage = selected.stage
        val progress = selected.progress?.coerceIn(0, PROGRESS_STEPS)
        val text = progress?.let { "$stage ($it%)" } ?: stage
        if (progress != null && progress > completed) {
            sizedStep(progress - completed) {}
            completed = progress
        }
        selected = indeterminateStep(text) { updates.receiveCatching().getOrNull() }
    }
}
