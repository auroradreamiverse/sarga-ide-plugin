package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.ide.projectView.ProjectView
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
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
import java.util.concurrent.atomic.AtomicLong

internal class SargaDebugProcess(
    session: XDebugSession,
    target: TargetRef,
    private val run: RunRef,
    private val ownsRun: Boolean,
    private val startDebugging: (IDebugProtocolServer) -> CompletableFuture<Void>,
    private val startAdapter: () -> Process = {
        sargaServerCommand(
            "debug-protocol",
            "aurora.dreamiverse.sarga.ide.adapter.debugprotocol.DebugAdapterMain",
            "--target",
            wireJson.toJson(target),
        ).createProcess()
    },
    private val reportDebugger: IntellijDebuggerObserver? = null,
) : XDebugProcess(session),
    IDebugProtocolClient {
    private val project = session.project
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val closed = AtomicBoolean()
    private val detached = AtomicBoolean()
    private val stopRevision = AtomicLong()
    private val breakpointLock = Any()
    private val breakpoints = linkedMapOf<String, MutableSet<XLineBreakpoint<SargaBreakpointProperties>>>()
    private var breakpointUpdate: CompletableFuture<Void> = CompletableFuture.completedFuture(null)
    @Volatile private var configured = false
    @Volatile private var thread: Int? = null
    @Volatile private var child: Process? = null
    @Volatile private var dap: IDebugProtocolServer? = null

    override fun getEditorsProvider() = object : XDebuggerEditorsProvider() {
        override fun getFileType() = SargaFileType

        override fun createDocument(
            project: Project, expression: com.intellij.xdebugger.XExpression, sourcePosition: XSourcePosition?, mode: EvaluationMode,
            context: String?,
        ) = EditorFactory.getInstance().createDocument(expression.expression)
    }

    override fun sessionInitialized() {
        reportDebugger?.invoke(IntellijDebuggerUpdate(run, "Starting"))
        session.setPauseActionSupported(false)
        session.addSessionListener(
            object : XDebugSessionListener {
                override fun breakpointsMuted(muted: Boolean) {
                    synchronized(breakpointLock) { breakpoints.keys.forEach(::queueBreakpoints) }
                }
            },
        )
        executor.execute {
            try {
                val process = startAdapter()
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
                val connection =
                    DSPLauncher.createClientLauncher(
                        this,
                        process.inputStream,
                        process.outputStream,
                        executor,
                    ) { it }
                val server = connection.remoteProxy
                dap = server
                connection.startListening()
                server
                    .initialize(initializationOptions())
                    .thenCompose { startDebugging(server) }
                    .whenComplete { _, failure -> if (failure != null) fail(failure) }
                process.onExit().thenAccept {
                    if (!closed.get()) {
                        val code = it.exitValue()
                        if (code != 0) {
                            print("Sarga debug adapter exited with code $code.\n", ConsoleViewContentType.ERROR_OUTPUT)
                        }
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
        val stopped = stopRevision.incrementAndGet()
        server
            .threads()
            .thenCompose { response ->
                val stacks = response.threads.map { SargaExecutionStack(it.id, it.name, server) }
                val active = stacks.firstOrNull { it.threadId == args.threadId } ?: stacks.firstOrNull()
                if (active == null) return@thenCompose CompletableFuture.completedFuture(Unit)
                active.loadTopFrame().thenApply {
                    onEdt {
                        if (closed.get() || stopRevision.get() != stopped) return@onEdt
                        val frame = active.getTopFrame() as? SargaStackFrame
                        val location = frame?.locationLabel() ?: args.reason
                        frame?.authoredSource?.let { ProjectView.getInstance(project).select(null, it, false) }
                        reportDebugger?.invoke(IntellijDebuggerUpdate(run, "Paused", location))
                        session.positionReached(
                            object : XSuspendContext() {
                                override fun getActiveExecutionStack(): XExecutionStack = active

                                override fun getExecutionStacks(): Array<XExecutionStack> = stacks.toTypedArray()
                            },
                        )
                    }
                }
            }.whenComplete { _, problem -> if (problem != null) report(problem) }
    }

    override fun continued(args: ContinuedEventArguments) {
        stopRevision.incrementAndGet()
        onEdt {
            if (closed.get()) return@onEdt
            reportDebugger?.invoke(IntellijDebuggerUpdate(run, "Running"))
            session.sessionResumed()
        }
    }

    override fun terminated(args: TerminatedEventArguments) {
        onEdt { session.stop() }
    }

    override fun output(args: OutputEventArguments) {
        val access = args.data as? Map<*, *>
        if (access?.get("type") == "sarga.debug.access") {
            val label =
                listOfNotNull(access["mode"] as? String, (access["reason"] as? String)?.takeIf(String::isNotBlank))
            reportDebugger?.invoke(IntellijDebuggerUpdate(run, access = label.joinToString(" · ")))
            return
        }
        reportDebugger?.invoke(IntellijDebuggerUpdate(run, log = args.output))
        val error = args.category == "stderr"
        print(args.output, if (error) ConsoleViewContentType.ERROR_OUTPUT else ConsoleViewContentType.NORMAL_OUTPUT)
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
        reportDebugger?.invoke(IntellijDebuggerUpdate(run, "Disconnected", finished = true))
        val server = dap
        val process = child
        val stop =
            if (server != null && process?.isAlive == true) {
                server
                    .disconnect(DisconnectArguments().apply { terminateDebuggee = ownsRun && !detached.get() })
                    .orTimeout(DETACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } else {
                CompletableFuture.completedFuture(null)
            }
        stop.whenCompleteAsync({ _, failure ->
            try {
                failure?.let(::report)
                runCatching { process?.outputStream?.close() }
                if (process != null && !process.waitFor(ADAPTER_EXIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                }
            } finally {
                executor.shutdownNow()
            }
        }, executor)
    }

    private fun detachIfRunning(selected: RunRef): Boolean {
        if (closed.get() || run.id != selected.id || run.role != selected.role ||
            run.build != selected.build || run.processId != selected.processId
        ) return false
        detached.set(true)
        session.stop()
        return true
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
        val active = if (session.areBreakpointsMuted()) emptyList() else breakpoints[url].orEmpty().toList()
        val file = VirtualFileManager.getInstance().findFileByUrl(url)?.takeIf { it.isInLocalFileSystem }
        val path = file?.localPathOrNull()?.toUri()?.toString()
        if (!configured || file == null || path == null) return
        val documents = FileDocumentManager.getInstance()
        val args = SetBreakpointsArguments().apply {
            source = Source().apply { this.path = path }
            sourceModified = documents.getCachedDocument(file)?.let(documents::isDocumentUnsaved) ?: false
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
        private const val DETACH_TIMEOUT_SECONDS = 12L
        private const val ADAPTER_EXIT_TIMEOUT_SECONDS = 8L

        suspend fun start(
            project: Project,
            target: TargetRef,
            selection: DebugRequest,
            source: SourceSpan? = null,
            report: IntellijDebuggerObserver? = null,
        ) {
            val run = selection.run
            val role = run.nativeBinding?.roleId ?: run.role
            val name = "Sarga ${target.target} · $role · process ${run.processId}"
            open(
                project,
                target,
                run,
                name,
                ownsRun = false,
                report = report,
            ) { it.attach(debugArguments(selection, source)) }
        }

        suspend fun launch(
            project: Project,
            target: TargetRef,
            request: DebugSessionAdoption,
            source: SourceSpan? = null,
            report: IntellijDebuggerObserver? = null,
        ) {
            val run = request.snapshot.run
            val selection = debugArguments(request, source)
            open(project, target, run, "Sarga ${target.target} · ${run.role}", ownsRun = true, report = report) {
                it.launch(selection)
            }
        }

        private fun debugArguments(
            selection: Any,
            source: SourceSpan?,
        ): Map<String, Any> =
            buildMap {
                put("sarga", selection)
                source?.takeIf { it.contentDigest != null }?.let { put("sargaSource", it) }
            }

        suspend fun detach(
            project: Project,
            run: RunRef,
        ): Boolean =
            withContext(Dispatchers.EDT) {
                XDebuggerManager.getInstance(project).debugSessions.any {
                    (it.debugProcess as? SargaDebugProcess)?.detachIfRunning(run) == true
                }
            }

        private suspend fun open(
            project: Project,
            target: TargetRef,
            run: RunRef,
            name: String,
            ownsRun: Boolean,
            report: IntellijDebuggerObserver?,
            start: (IDebugProtocolServer) -> CompletableFuture<Void>,
        ) = withContext(Dispatchers.EDT) {
            val starter =
                object : XDebugProcessStarter() {
                    override fun start(session: XDebugSession): XDebugProcess =
                        SargaDebugProcess(session, target, run, ownsRun, start, reportDebugger = report)
                }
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

private fun initializationOptions(): InitializeRequestArguments =
    InitializeRequestArguments().apply {
        adapterID = "sarga"
        linesStartAt1 = true
        columnsStartAt1 = true
        pathFormat = "uri"
        supportsVariableType = true
        supportsProgressReporting = true
    }
