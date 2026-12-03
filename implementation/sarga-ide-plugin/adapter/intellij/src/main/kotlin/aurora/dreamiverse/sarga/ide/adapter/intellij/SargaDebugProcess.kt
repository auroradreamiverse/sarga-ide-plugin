package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugAttachReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.intellij.xdebugger.evaluation.EvaluationMode
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XSuspendContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.debug.CapabilitiesEventArguments
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments
import org.eclipse.lsp4j.debug.ContinueArguments
import org.eclipse.lsp4j.debug.ContinuedEventArguments
import org.eclipse.lsp4j.debug.DisconnectArguments
import org.eclipse.lsp4j.debug.InitializeRequestArguments
import org.eclipse.lsp4j.debug.NextArguments
import org.eclipse.lsp4j.debug.OutputEventArguments
import org.eclipse.lsp4j.debug.PauseArguments
import org.eclipse.lsp4j.debug.SetBreakpointsArguments
import org.eclipse.lsp4j.debug.Source
import org.eclipse.lsp4j.debug.SourceBreakpoint
import org.eclipse.lsp4j.debug.StepInArguments
import org.eclipse.lsp4j.debug.StepOutArguments
import org.eclipse.lsp4j.debug.StoppedEventArguments
import org.eclipse.lsp4j.debug.TerminatedEventArguments
import org.eclipse.lsp4j.debug.launch.DSPLauncher
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class SargaDebugProcess(
    session: XDebugSession,
    private val target: TargetRef,
    private val selection: Any,
    private val mode: String,
) : XDebugProcess(session), IDebugProtocolClient {
    private val project = session.project
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val closed = AtomicBoolean()
    private val breakpointLock = Any()
    private val breakpoints = linkedMapOf<String, MutableSet<XLineBreakpoint<SargaBreakpointProperties>>>()
    private var breakpointUpdate: CompletableFuture<Void> = CompletableFuture.completedFuture(null)
    @Volatile private var configured = false
    @Volatile private var thread: Int? = null
    @Volatile private var child: Process? = null
    @Volatile private var dap: IDebugProtocolServer? = null
    @Volatile private var respondToReview: ((Map<String, Any?>) -> Unit)? = null

    override fun getEditorsProvider() = object : XDebuggerEditorsProvider() {
        override fun getFileType() = SargaFileType

        override fun createDocument(
            project: Project, expression: com.intellij.xdebugger.XExpression, sourcePosition: XSourcePosition?, mode: EvaluationMode,
            context: String?,
        ) = EditorFactory.getInstance().createDocument(expression.expression)
    }

    override fun sessionInitialized() {
        session.setPauseActionSupported(false)
        session.addSessionListener(object : XDebugSessionListener {
            override fun breakpointsMuted(muted: Boolean) {
                synchronized(breakpointLock) { breakpoints.keys.forEach(::queueBreakpoints) }
            }
        })
        executor.execute {
            try {
                val process = sargaServerCommand(
                    "debug-protocol", "aurora.dreamiverse.sarga.ide.adapter.debugprotocol.DebugAdapterMain",
                    "--target", wireJson.toJson(target),
                ).createProcess()
                child = process
                if (closed.get()) {
                    process.destroy()
                    return@execute
                }
                executor.execute {
                    process.errorStream.bufferedReader().useLines { lines ->
                        lines.forEach { print("$it\n", ConsoleViewContentType.ERROR_OUTPUT) }
                    }
                }
                val connection = DSPLauncher.createClientLauncher(this, process.inputStream, process.outputStream, executor) { it }
                val server = connection.remoteProxy
                dap = server
                respondToReview = { decision ->
                    connection.remoteEndpoint.request("sarga/approveDebugAttach", decision).whenComplete { _, problem ->
                        if (problem != null && !closed.get()) report(problem)
                    }
                }
                connection.startListening()
                val options = InitializeRequestArguments().apply {
                    adapterID = "sarga"
                    linesStartAt1 = true
                    columnsStartAt1 = true
                    pathFormat = "uri"
                    supportsVariableType = true
                    supportsProgressReporting = true
                }
                server.initialize(options).thenCompose {
                    val request = mapOf("sarga" to selection, "reviewLivePlan" to true)
                    if (mode == "launch") server.launch(request) else server.attach(request)
                }.whenComplete { _, failure -> if (failure != null) fail(failure) }
                process.onExit().thenAccept {
                    if (!closed.get()) {
                        val code = it.exitValue()
                        if (code != 0) print("Sarga debug adapter exited with code $code.\n", ConsoleViewContentType.ERROR_OUTPUT)
                        onEdt { session.stop() }
                    }
                }
            } catch (failure: Exception) {
                if (!closed.get()) fail(failure)
            }
        }
    }

    override fun initialized() {
        val server = dap ?: return
        val beforeStart = synchronized(breakpointLock) {
            configured = true
            breakpoints.keys.forEach(::queueBreakpoints)
            breakpointUpdate
        }
        beforeStart.thenCompose { server.configurationDone(ConfigurationDoneArguments()) }
            .whenComplete { _, problem -> if (problem != null) fail(problem) }
    }

    override fun capabilities(args: CapabilitiesEventArguments) {
        // Standard DAP has no pause capability flag. The adapter rejects unsupported commands explicitly.
        onEdt { session.setPauseActionSupported(true) }
    }

    override fun stopped(args: StoppedEventArguments) {
        val server = dap ?: return
        thread = args.threadId
        server.threads().thenCompose { response ->
            val stacks = response.threads.map { SargaExecutionStack(it.id, it.name, server) }
            val active = stacks.firstOrNull { it.threadId == args.threadId } ?: stacks.firstOrNull()
            if (active == null) return@thenCompose CompletableFuture.completedFuture(Unit)
            active.loadTopFrame().thenApply {
                onEdt {
                    session.positionReached(object : XSuspendContext() {
                        override fun getActiveExecutionStack(): XExecutionStack = active
                        override fun getExecutionStacks(): Array<XExecutionStack> = stacks.toTypedArray()
                    })
                }
            }
        }.whenComplete { _, problem -> if (problem != null) report(problem) }
    }

    override fun continued(args: ContinuedEventArguments) = onEdt { session.sessionResumed() }

    override fun terminated(args: TerminatedEventArguments) {
        onEdt { session.stop() }
    }

    override fun output(args: OutputEventArguments) {
        val review = (args.data as? Map<*, *>)?.get("sargaDebugAttachReview")
        if (review != null) {
            val plan = wireJson.fromJson(wireJson.toJsonTree(review), DebugAttachReview::class.java)
            executor.execute { reviewAttach(plan) }
            return
        }
        val error = args.category == "stderr"
        print(args.output, if (error) ConsoleViewContentType.ERROR_OUTPUT else ConsoleViewContentType.NORMAL_OUTPUT)
    }

    private fun reviewAttach(plan: DebugAttachReview) {
        if (closed.get()) return
        val detail = listOfNotNull(
            "${plan.mode} · ${plan.roleId} · ${plan.destinationId}",
            "Run ${plan.runId} · process ${plan.processRef}", plan.worldId?.let { "World $it" },
            "Build ${plan.buildFingerprint}",
        ).joinToString("\n")
        val grant: ActionGrant? = runCatching {
            runBlocking {
                project.service<IntellijRequests>().review(
                    target.workspace, "debug.attach", plan.planRevision, "Attach to this live Sarga process?\n$detail",
                )
            }
        }.onFailure(::report).getOrNull()
        if (!closed.get()) respondToReview?.invoke(
            mapOf("planId" to plan.planId, "planRevision" to plan.planRevision, "grant" to grant),
        )
    }

    override fun startPausing() = control { server, id ->
        server.pause(PauseArguments().apply { threadId = id })
    }

    override fun resume(context: XSuspendContext?) = control { server, id ->
        server.continue_(ContinueArguments().apply { threadId = id })
    }

    override fun startStepOver(context: XSuspendContext?) = control { server, id ->
        server.next(NextArguments().apply { threadId = id })
    }

    override fun startStepInto(context: XSuspendContext?) = control { server, id ->
        server.stepIn(StepInArguments().apply { threadId = id })
    }

    override fun startStepOut(context: XSuspendContext?) = control { server, id ->
        server.stepOut(StepOutArguments().apply { threadId = id })
    }

    override fun stop() {
        if (!closed.compareAndSet(false, true)) return
        val server = dap
        val process = child
        val stop = if (server != null && process?.isAlive == true) {
            server.disconnect(DisconnectArguments().apply { terminateDebuggee = mode == "launch" })
                .orTimeout(3, TimeUnit.SECONDS)
        } else CompletableFuture.completedFuture(null)
        stop.whenComplete { _, _ ->
            try {
                runCatching { process?.outputStream?.close() }
                process?.destroy()
            } finally {
                executor.shutdownNow()
            }
        }
    }

    override fun getBreakpointHandlers(): Array<XBreakpointHandler<*>> =
        arrayOf(object : XBreakpointHandler<XLineBreakpoint<SargaBreakpointProperties>>(SargaBreakpointType::class.java) {
            override fun registerBreakpoint(breakpoint: XLineBreakpoint<SargaBreakpointProperties>) {
                synchronized(breakpointLock) {
                    breakpoints.getOrPut(breakpoint.fileUrl) { linkedSetOf() }.add(breakpoint)
                    queueBreakpoints(breakpoint.fileUrl)
                }
            }

            override fun unregisterBreakpoint(breakpoint: XLineBreakpoint<SargaBreakpointProperties>, temporary: Boolean) {
                synchronized(breakpointLock) {
                    breakpoints[breakpoint.fileUrl]?.remove(breakpoint)
                    queueBreakpoints(breakpoint.fileUrl)
                }
            }
        })

    private fun queueBreakpoints(url: String) {
        val server = dap ?: return
        if (!configured) return
        val active = if (session.areBreakpointsMuted()) emptyList() else breakpoints[url].orEmpty().toList()
        val path = VirtualFileManager.getInstance().findFileByUrl(url)?.takeIf { it.isInLocalFileSystem }
            ?.toNioPath()?.toUri()?.toString() ?: return
        val args = SetBreakpointsArguments().apply {
            source = Source().apply { this.path = path }
            breakpoints = active.map { selected ->
                SourceBreakpoint().apply {
                    line = selected.line + 1
                    condition = selected.conditionExpression?.expression
                    logMessage = selected.logExpressionObject?.expression
                }
            }.toTypedArray()
        }
        breakpointUpdate = breakpointUpdate.handle { _, _ -> null }.thenCompose {
            server.setBreakpoints(args).handle { response, failure ->
                onEdt {
                    active.forEachIndexed { index, selected ->
                        val binding = response?.breakpoints?.getOrNull(index)
                        if (binding?.isVerified == true) session.setBreakpointVerified(selected)
                        else session.setBreakpointInvalid(selected, binding?.message ?: failure?.message ?: "Pending")
                    }
                }
                null
            }
        }
    }

    private fun control(send: (IDebugProtocolServer, Int) -> CompletableFuture<*>) {
        val server = dap ?: return
        val id = (session.currentStackFrame as? SargaStackFrame)?.threadId ?: thread
        val selected = if (id != null) CompletableFuture.completedFuture(id)
            else server.threads().thenApply { checkNotNull(it.threads.firstOrNull()?.id) { "No runtime thread is available." } }
        selected.thenCompose { send(server, it) }.whenComplete { _, problem -> if (problem != null) report(problem) }
    }

    private fun fail(problem: Throwable) {
        report(problem)
        onEdt { session.stop() }
    }

    private fun report(problem: Throwable) =
        print("Sarga debug · ${problem.cause?.message ?: problem.message}\n", ConsoleViewContentType.ERROR_OUTPUT)

    private fun print(text: String, style: ConsoleViewContentType) = onEdt { session.consoleView?.print(text, style) }

    private fun onEdt(action: () -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed) action()
        }
    }

    companion object {
        suspend fun start(project: Project, target: TargetRef, selection: Any, mode: String) = withContext(Dispatchers.EDT) {
            val starter = object : XDebugProcessStarter() {
                override fun start(session: XDebugSession): XDebugProcess = SargaDebugProcess(session, target, selection, mode)
            }
            val runtime =
                when (selection) {
                    is DebugRequest -> {
                        val run = selection.run
                        "${run.nativeBinding?.roleId ?: run.role} · process ${run.processId}"
                    }

                    is DebugLaunch -> {
                        selection.role
                    }

                    else -> {
                        null
                    }
                }
            val name = listOfNotNull("Sarga ${target.target}", runtime).joinToString(" · ")
            XDebuggerManager
                .getInstance(project)
                .newSessionBuilder(starter)
                .sessionName(name)
                .showTab(true)
                .startSession()
        }
    }
}

internal class SargaBreakpointType : XLineBreakpointType<SargaBreakpointProperties>("sarga-line", "Sarga Line Breakpoints") {
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean = file.fileType == SargaFileType

    override fun createBreakpointProperties(file: VirtualFile, line: Int) = SargaBreakpointProperties()
}

internal class SargaBreakpointProperties : XBreakpointProperties<SargaBreakpointProperties>() {
    override fun getState() = this
    override fun loadState(state: SargaBreakpointProperties) = Unit
}
