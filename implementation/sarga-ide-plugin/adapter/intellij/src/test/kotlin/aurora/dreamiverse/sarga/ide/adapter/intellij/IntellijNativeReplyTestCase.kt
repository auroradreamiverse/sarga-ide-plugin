package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.TextDocumentService
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture

/**
 * Uses the platform's test-only LSP wrapper for native replies that require launching a game,
 * renderer, or publishing provider, or for reporting a provider fault at an exact point in a
 * workflow. The plugin still starts its packaged LSP client and uses the real editor controls.
 */
internal abstract class IntellijNativeReplyTestCase : IntellijSdkPlatformTestCase() {
    private val pending = ArrayDeque<Exchange>()
    private val controlled = mutableSetOf<String>()

    override fun setUp() {
        super.setUp()
        val manager = LspClientManager.getInstance(project)
        val provider = IntellijSourceFeatures::class.java
        val existing = manager.getClients(provider).toSet()
        val attached = CompletableDeferred<Unit>()
        manager.addLsp4jServerWrapper({ client, server ->
            if (client.providerClass != provider) {
                server
            } else {
                attached.complete(Unit)
                val protocol = SargaRuntimeServer::class.java
                Proxy.newProxyInstance(protocol.classLoader, arrayOf(protocol)) { _, method, args ->
                    val response = dispatch(server, method, args)
                    if (method.name == "getTextDocumentService" && response is TextDocumentService &&
                        synchronized(pending) { controlled.any(textDocumentReplies::contains) }
                    ) {
                        wrapTextDocuments(response)
                    } else {
                        response
                    }
                } as SargaRuntimeServer
            }
        }, testRootDisposable)
        // The project activity can start a client during fixture setup. Only new connectors install wrappers.
        manager.stopClients(provider)
        interact(20_000) {
            withTimeout(12_000) {
                while (manager.getClients(provider).any(existing::contains)) delay(20)
                requests.client()
                attached.await()
            }
        }
    }

    private fun dispatch(
        delegate: Any,
        method: Method,
        args: Array<out Any?>?,
    ): Any? {
        try {
            val response =
                synchronized(pending) {
                    if (method.name !in controlled) {
                        null
                    } else {
                        val next =
                            checkNotNull(pending.removeFirstOrNull()) {
                                "Unexpected Sarga reply request ${method.name}."
                            }
                        assertEquals("Native request order", next.method, method.name)
                        next.reply
                    }
                }
            if (response != null) return response(wireJson.toJsonTree(checkNotNull(args).single()))
        } catch (problem: AssertionError) {
            // Complete the test channel so a failed request assertion reaches the calling test.
            return CompletableFuture.failedFuture<Any>(problem)
        } catch (problem: IllegalStateException) {
            return CompletableFuture.failedFuture<Any>(problem)
        }
        try {
            return method.invoke(delegate, *(args ?: emptyArray()))
        } catch (problem: InvocationTargetException) {
            throw problem.targetException
        }
    }

    private fun wrapTextDocuments(delegate: TextDocumentService): TextDocumentService {
        val protocol = TextDocumentService::class.java
        return Proxy.newProxyInstance(protocol.classLoader, arrayOf(protocol)) { _, method, args ->
            dispatch(delegate, method, args)
        } as TextDocumentService
    }

    /** Supplies malformed and mixed symbol replies that a healthy Sarga host cannot produce. */
    protected fun nativeSymbols(
        symbols: List<Either<SymbolInformation, DocumentSymbol>>?,
        verify: (DocumentSymbolParams) -> Unit,
    ) {
        nativeExchange("documentSymbol") { payload ->
            verify(decode<DocumentSymbolParams>(payload))
            CompletableFuture.completedFuture(symbols)
        }
    }

    override fun tearDown() {
        try {
            synchronized(pending) {
                assertTrue("Unused native replies: ${pending.map(Exchange::method)}", pending.isEmpty())
            }
        } finally {
            super.tearDown()
        }
    }

    protected fun nativeReply(
        method: String,
        value: Any = Unit,
        verify: (JsonElement) -> Unit = {},
    ) {
        nativeExchange(method) { payload ->
            verify(payload)
            CompletableFuture.completedFuture(reply(value))
        }
    }

    protected fun nativeReject(
        method: String,
        diagnostic: Diagnostic,
        verify: (JsonElement) -> Unit = {},
    ) {
        nativeExchange(method) { payload ->
            verify(payload)
            CompletableFuture.completedFuture(reply(null, listOf(diagnostic), OperationPhase.FAILED))
        }
    }

    protected fun nativeRead(
        method: String,
        value: Any,
        verify: (JsonElement) -> Unit = {},
    ) {
        nativeExchange(method) { payload ->
            verify(payload)
            CompletableFuture.completedFuture(SargaReply(value, emptyList()))
        }
    }

    protected fun nativeExchange(
        method: String,
        send: (JsonElement) -> CompletableFuture<*>,
    ) {
        synchronized(pending) {
            controlled += method
            pending += Exchange(method, send)
        }
    }

    protected fun reply(
        value: Any?,
        diagnostics: List<Diagnostic> = emptyList(),
        phase: OperationPhase? = null,
    ): JsonObject = wireJson.toJsonTree(SargaReply(value, diagnostics, phase)).asJsonObject

    protected fun <T> withReview(
        answer: (String) -> Int,
        exercise: () -> T,
    ): T {
        val previous = TestDialogManager.setTestDialog(answer)
        return try {
            exercise()
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    protected fun withEvidenceWindow(exercise: (ToolWindow) -> Unit) {
        val manager = ToolWindowManager.getInstance(project)
        val original = manager.getToolWindow("Sarga")
        val window = original ?: manager.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(window)
        } finally {
            if (original == null) manager.unregisterToolWindow("Sarga")
        }
    }

    protected fun evidenceText(
        window: ToolWindow,
        title: String,
    ): String {
        val content = checkNotNull(window.contentManager.selectedContent)
        assertEquals(title, content.displayName)
        val text = checkNotNull(UIUtil.findComponentOfType(content.component, JBTextArea::class.java))
        assertFalse(text.isEditable)
        return text.text
    }

    private companion object {
        val textDocumentReplies = setOf("documentSymbol", "implementation", "rename")
    }

    private data class Exchange(
        val method: String,
        val reply: (JsonElement) -> CompletableFuture<*>,
    )
}
