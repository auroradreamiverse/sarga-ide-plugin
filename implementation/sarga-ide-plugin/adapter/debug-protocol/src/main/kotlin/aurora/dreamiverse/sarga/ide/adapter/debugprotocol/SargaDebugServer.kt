package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ExecutionClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.debug.CancelArguments
import org.eclipse.lsp4j.debug.Capabilities
import org.eclipse.lsp4j.debug.CapabilitiesEventArguments
import org.eclipse.lsp4j.debug.ConfigurationDoneArguments
import org.eclipse.lsp4j.debug.ContinueArguments
import org.eclipse.lsp4j.debug.ContinueResponse
import org.eclipse.lsp4j.debug.ContinuedEventArguments
import org.eclipse.lsp4j.debug.DisconnectArguments
import org.eclipse.lsp4j.debug.EvaluateArguments
import org.eclipse.lsp4j.debug.EvaluateResponse
import org.eclipse.lsp4j.debug.ExitedEventArguments
import org.eclipse.lsp4j.debug.InitializeRequestArguments
import org.eclipse.lsp4j.debug.InvalidatedEventArguments
import org.eclipse.lsp4j.debug.NextArguments
import org.eclipse.lsp4j.debug.OutputEventArguments
import org.eclipse.lsp4j.debug.PauseArguments
import org.eclipse.lsp4j.debug.ProcessEventArguments
import org.eclipse.lsp4j.debug.ProcessEventArgumentsStartMethod
import org.eclipse.lsp4j.debug.ProgressEndEventArguments
import org.eclipse.lsp4j.debug.ProgressStartEventArguments
import org.eclipse.lsp4j.debug.ProgressUpdateEventArguments
import org.eclipse.lsp4j.debug.Scope
import org.eclipse.lsp4j.debug.ScopesArguments
import org.eclipse.lsp4j.debug.ScopesResponse
import org.eclipse.lsp4j.debug.SetBreakpointsArguments
import org.eclipse.lsp4j.debug.SetBreakpointsResponse
import org.eclipse.lsp4j.debug.SetExceptionBreakpointsArguments
import org.eclipse.lsp4j.debug.SetExceptionBreakpointsResponse
import org.eclipse.lsp4j.debug.StackFrame
import org.eclipse.lsp4j.debug.StackTraceArguments
import org.eclipse.lsp4j.debug.StackTraceResponse
import org.eclipse.lsp4j.debug.StepInArguments
import org.eclipse.lsp4j.debug.StepOutArguments
import org.eclipse.lsp4j.debug.SteppingGranularity
import org.eclipse.lsp4j.debug.StoppedEventArguments
import org.eclipse.lsp4j.debug.TerminateArguments
import org.eclipse.lsp4j.debug.TerminatedEventArguments
import org.eclipse.lsp4j.debug.Thread as DapThread
import org.eclipse.lsp4j.debug.ThreadEventArguments
import org.eclipse.lsp4j.debug.ThreadsResponse
import org.eclipse.lsp4j.debug.Variable
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.VariablesArgumentsFilter
import org.eclipse.lsp4j.debug.VariablesResponse
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.eclipse.lsp4j.jsonrpc.MessageConsumer
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

internal class SargaDebugServer(
    private val selection: DapConfiguration,
    private val execution: ExecutionClientApi,
    private val adoption: DebugSessionAccess,
    private val initialCapabilities: Result<CapabilitySet>,
    private val executor: Executor,
) : IDebugProtocolServer, AutoCloseable {
    private val lock = Any()
    private val handles = DapHandles()
    private val requestIds = ThreadLocal<Int?>()

    @Volatile
    private var client: IDebugProtocolClient = DisconnectedEditor
    private var sourceFiles: DapSourceFiles? = null
    private var reviewedSource: SourceSpan? = null
    private var progress = false
    private var invalidation = false
    private var variableTypes = false
    private var configured = false
    private var closed = false
    private var ownership = RunOwnership.ATTACHED
    private var pending: DapStartup? = null
    private var snapshot: DebugSnapshot? = null
    private var observation: Operation<DebugSnapshot>? = null

    fun connect(client: IDebugProtocolClient) {
        this.client = client
    }

    fun requestSequence(consumer: MessageConsumer): MessageConsumer = MessageConsumer { message ->
        requestIds.set((message as? RequestMessage)?.id?.toIntOrNull())
        try {
            consumer.consume(message)
        } finally {
            requestIds.remove()
        }
    }

    override fun initialize(args: InitializeRequestArguments): CompletableFuture<Capabilities> = request {
        synchronized(lock) {
            if (sourceFiles != null || closed) throw badRequest("This adapter session is already initialized or closed.")
            if (args.pathFormat != null && args.pathFormat !in setOf("path", "uri")) {
                throw badRequest("Use local source paths or file URIs.")
            }
            sourceFiles = DapSourceFiles(selection.target.workspace.root, args)
            progress = args.supportsProgressReporting == true
            invalidation = args.supportsInvalidatedEvent == true
            variableTypes = args.supportsVariableType == true
            val available = (initialCapabilities as? Result.Success)?.value?.supported().orEmpty()
            capabilities(available, false)
        }
    }

    override fun launch(args: Map<String, Any>): CompletableFuture<Void?> {
        val existing =
            try {
                selection.adoption(args)
            } catch (failure: IllegalArgumentException) {
                return CompletableFuture.failedFuture(badRequest(failure.message.orEmpty()))
            }
        val owner = if (existing == null) RunOwnership.ADAPTER else RunOwnership.EDITOR
        return start("Launch Sarga game", owner, args) {
            if (existing != null) {
                adoption.adopt(existing)
            } else {
                val selected = selection.launch(args)
                execution.debugGame(selected.request, selected.role)
            }
        }
    }

    override fun attach(args: Map<String, Any>): CompletableFuture<Void?> =
        start("Attach to Sarga run", RunOwnership.ATTACHED, args) { execution.attach(selection.attach(args)) }

    private fun start(
        title: String,
        owner: RunOwnership,
        arguments: Map<String, Any>,
        start: () -> Operation<DebugSnapshot>,
    ): CompletableFuture<Void?> {
        val attempt = synchronized(lock) {
            if (closed || sourceFiles == null || pending != null || snapshot != null) {
                return CompletableFuture.failedFuture(badRequest("Initialize the adapter and select one debugging session."))
            }
            DapStartup(requestIds.get(), selection.target).also { pending = it }
        }
        val result = request<Void?> {
            try {
                val op = synchronized(lock) {
                    attempt.checkActive(closed)
                    reviewedSource = selection.reviewedSource(arguments)
                    start().also { attempt.operation = it }
                }
                if (progress) client.progressStart(progressStarted(op.id, title, attempt.requestId))
                try {
                    val live = collect(attempt, op, owner.stopOnClose)
                    admit(attempt, live, owner)
                } finally {
                    if (progress) client.progressEnd(ProgressEndEventArguments().apply { progressId = op.id })
                }
                null
            } finally {
                synchronized(lock) {
                    if (pending === attempt) pending = null
                }
            }
        }
        result.whenComplete { _, _ ->
            if (result.isCancelled) synchronized(lock) { cancelStartup(attempt) }
        }
        return result
    }

    private fun admit(
        attempt: DapStartup,
        live: DebugSnapshot,
        owner: RunOwnership,
    ) {
        synchronized(lock) {
            if (closed || attempt.cancelled) {
                execution.detach(live.run)
                if (owner.stopOnClose) execution.stop(live.run)
                throw cancelled()
            }
            ownership = owner
            update(live)
            pending = null
            client.capabilities(capabilitiesChanged(live.capabilities, owner.canTerminate))
            CheckpointOutput.publishAccess(client, live)
            client.process(processEvent(live.run, owner.canTerminate))
            client.initialized()
        }
    }

    private fun collect(
        attempt: DapStartup,
        operation: Operation<DebugSnapshot>,
        stopOnFailure: Boolean,
    ): DebugSnapshot {
        try {
            operation.events().use { stream ->
                val events = stream.iterator()
                while (events.hasNext()) {
                    val event = events.next()
                    attempt.record(operation.id, event)
                    synchronized(lock) { attempt.checkActive(closed) }
                    event.diagnostics.forEach(::output)
                    if (progress) client.progressUpdate(progressUpdated(operation.id, event.stage, event.progress))
                    attempt.terminal(event)?.let { return it.accept() }
                }
            }
            throw badRequest("The SDK ended the attachment without a debugger snapshot.")
        } catch (failure: Exception) {
            runCatching { operation.cancel() }
            attempt.reported?.let { stopped ->
                runCatching { execution.detach(stopped.run) }
                if (stopOnFailure) runCatching { execution.stop(stopped.run) }
            }
            throw failure
        }
    }

    override fun cancel(args: CancelArguments): CompletableFuture<Void?> = request {
        synchronized(lock) {
            val active = pending
            if (active != null && (args.progressId != null && args.progressId == active.operation?.id ||
                    args.requestId != null && args.requestId == active.requestId)) {
                cancelStartup(active)
            }
        }
        null
    }

    override fun configurationDone(args: ConfigurationDoneArguments): CompletableFuture<Void?> =
        activeRequest { current ->
            if (!configured) {
                val next =
                    if (ownership.canTerminate && "configuration-done" in current.capabilities.supported()) {
                        command(current, "configuration-done")
                    } else {
                        current
                    }
                configured = true
                if (next.inspectable()) stopped(next)
                observe(next)
            }
            null
        }

    override fun setBreakpoints(args: SetBreakpointsArguments): CompletableFuture<SetBreakpointsResponse> = request {
        synchronized(lock) {
            val files = sourceFiles ?: throw badRequest("Initialize the adapter before configuring breakpoints.")
            val current = snapshot
            val allowed = current?.capabilities?.supported().orEmpty()
            SetBreakpointsResponse().apply {
                breakpoints =
                    DapBreakpoints(files, reviewedSource).apply(args, allowed) { update ->
                        command(checkNotNull(current), "breakpoints.replace", breakpoints = update).bindings
                    }
            }
        }
    }

    override fun setExceptionBreakpoints(args: SetExceptionBreakpointsArguments): CompletableFuture<SetExceptionBreakpointsResponse> = request {
        if (!args.filters.isNullOrEmpty() || !args.filterOptions.isNullOrEmpty() || !args.exceptionOptions.isNullOrEmpty()) {
            throw badRequest("The SDK has not reported supported exception filters for this session.")
        }
        SetExceptionBreakpointsResponse().apply { breakpoints = emptyArray() }
    }

    override fun threads(): CompletableFuture<ThreadsResponse> =
        activeRequest { current ->
            if (current.inspectable() && "threads" in current.capabilities.supported()) command(current, "threads")
            ThreadsResponse().apply {
                threads =
                    handles
                        .nativeThreads()
                        .map { native ->
                            DapThread().apply {
                                id = checkNotNull(handles.threadId(native.id))
                                name = native.name
                            }
                        }.toTypedArray()
            }
        }

    override fun stackTrace(args: StackTraceArguments): CompletableFuture<StackTraceResponse> =
        activeRequest { current ->
            val thread = thread(args.threadId)
            val selected =
                if (current.inspectable() && "stack" in current.capabilities.supported()) {
                    command(current, "stack", thread = thread)
                } else {
                    current
                }
            val frames = if (selected.inspectable()) selected.frames.filter { it.threadId == thread } else emptyList()
            val start = args.startFrame ?: 0
            val count = args.levels ?: 0
            StackTraceResponse().apply {
                totalFrames = frames.size
                stackFrames = page(frames, start, count).map(::frame).toTypedArray()
            }
        }

    override fun scopes(args: ScopesArguments): CompletableFuture<ScopesResponse> =
        activeRequest { current ->
            val frame = handles.nativeFrame(args.frameId) ?: throw unavailableScope()
            ScopesResponse().apply {
                scopes =
                    if ("scopes" in current.capabilities.supported()) {
                        command(current, "scopes", frame = frame.frameId)
                            .scopes
                            .map { native ->
                                Scope().apply {
                                    name = native.name
                                    presentationHint =
                                        native.category.takeIf { it in setOf("locals", "arguments", "registers") }
                                    variablesReference =
                                        handles.scope(DapVariableSource(native.reference, native = true))
                                    setExpensive(false)
                                }
                            }.toTypedArray()
                    } else if (frame.values.isEmpty()) {
                        emptyArray()
                    } else {
                        arrayOf(
                            Scope().apply {
                                name = "Frame values"
                                variablesReference = handles.scope(DapVariableSource(frame.frameId, native = false))
                                namedVariables = frame.values.size
                                setExpensive(false)
                            },
                        )
                    }
            }
        }

    override fun variables(args: VariablesArguments): CompletableFuture<VariablesResponse> =
        activeRequest { current ->
            val source = handles.scopeReference(args.variablesReference) ?: throw unavailableScope()
            val values =
                if (source.native) {
                    command(current, "variables", variablesReference = source.reference).variables
                } else {
                    val frame = current.frames.find { it.frameId == source.reference } ?: throw unavailableScope()
                    if (args.filter == VariablesArgumentsFilter.INDEXED) emptyList() else frame.values
                }
            VariablesResponse().apply {
                variables =
                    page(values, args.start ?: 0, args.count ?: 0)
                        .map { value ->
                            Variable().apply {
                                name = value.name
                                this.value = value.display
                                if (variableTypes) type = value.type
                                variablesReference =
                                    value.childReference?.let {
                                        handles.scope(DapVariableSource(it, native = true))
                                    } ?: 0
                            }
                        }.toTypedArray()
            }
        }

    override fun evaluate(args: EvaluateArguments): CompletableFuture<EvaluateResponse> =
        activeRequest { current ->
            val frameId = args.frameId?.let { handles.nativeFrame(it)?.frameId ?: throw unavailableScope() }
            val activeFrame =
                if (frameId == null && "stack" in current.capabilities.supported()) {
                    val thread = current.stoppedThreadId ?: throw unavailableScope()
                    val stack = command(current, "stack", thread = thread)
                    stack.frames.firstOrNull { it.threadId == thread }?.frameId ?: throw unavailableScope()
                } else {
                    frameId
                }
            val action = if (args.context == "hover") "evaluate.hover" else "evaluate"
            val evaluated = command(current, action, frame = activeFrame, expression = args.expression)
            val found = evaluated.evaluation ?: throw badRequest("The SDK did not return a value for the expression.")
            EvaluateResponse().apply {
                result = found.display
                if (variableTypes) type = found.type
                variablesReference =
                    found.childReference?.let { handles.scope(DapVariableSource(it, native = true)) } ?: 0
            }
        }

    override fun continue_(args: ContinueArguments): CompletableFuture<ContinueResponse> = activeRequest { current ->
        val continued = command(current, "resume", thread = thread(args.threadId), singleThread = args.singleThread)
        ContinueResponse().apply { allThreadsContinued = continued.mode == "running" && args.singleThread != true }
    }

    override fun next(args: NextArguments): CompletableFuture<Void?> =
        control("step-over", args.threadId, args.singleThread, args.granularity)

    override fun stepIn(args: StepInArguments): CompletableFuture<Void?> =
        control("step-in", args.threadId, args.singleThread, args.granularity, args.targetId)

    override fun stepOut(args: StepOutArguments): CompletableFuture<Void?> =
        control("step-out", args.threadId, args.singleThread, args.granularity)

    override fun pause(args: PauseArguments): CompletableFuture<Void?> = control("pause", args.threadId, null)

    private fun control(
        action: String,
        threadId: Int,
        singleThread: Boolean?,
        granularity: SteppingGranularity? = null,
        targetId: Int? = null,
    ): CompletableFuture<Void?> = activeRequest { current ->
        if (targetId != null) throw badRequest("The SDK has not reported eligible step-in targets.")
        if (granularity != null && granularity != SteppingGranularity.STATEMENT &&
            "stepping-granularity" !in current.capabilities.supported()) {
            throw badRequest("The SDK does not expose the requested stepping granularity.")
        }
        val nativeGranularity = granularity?.name?.lowercase()?.takeIf { "stepping-granularity" in current.capabilities.supported() }
        command(current, action, thread = thread(threadId), singleThread = singleThread, granularity = nativeGranularity)
        null
    }

    override fun terminate(args: TerminateArguments): CompletableFuture<Void?> =
        request {
            synchronized(lock) {
                if (!ownership.canTerminate || args.restart == true) {
                    throw badRequest("Only the debug session's own launch can be stopped here.")
                }
                finish(terminate = true)
            }
            null
        }

    override fun disconnect(args: DisconnectArguments): CompletableFuture<Void?> =
        request {
            synchronized(lock) {
                val terminate = args.terminateDebuggee ?: ownership.stopOnClose
                if (ownership.stopOnClose && !terminate) {
                    throw badRequest("To detach and leave the game running, attach to a run managed by the editor.")
                }
                val stopsAttached = terminate && !ownership.canTerminate
                if (args.restart == true || args.suspendDebuggee == true || stopsAttached) {
                    throw badRequest("Choose a supported disconnect action for the selected run.")
                }
                finish(terminate)
            }
            null
        }

    override fun close() {
        synchronized(lock) {
            runCatching { finish(ownership.stopOnClose, notify = false) }
        }
    }

    private fun finish(
        terminate: Boolean,
        notify: Boolean = true,
    ) {
        if (closed) return
        val live = snapshot
        if (live != null) {
            if (terminate) execution.stop(live.run).accept()
            val detached = execution.detach(live.run)
            if (terminate) {
                // The runtime has already stopped. A debugger cleanup diagnostic must not turn it into a failed stop.
                (detached as? Result.Failure)?.diagnostics?.forEach(::output)
            } else {
                detached.accept()
            }
        }
        closed = true
        pending?.let(::cancelStartup)
        pending = null
        cancelObservation()
        snapshot = null
        handles.clear()
        if (notify && live != null) client.terminated(TerminatedEventArguments())
    }

    private fun cancelStartup(start: DapStartup) {
        if (start.cancelled) return
        start.cancelled = true
        start.operation?.cancel()
    }

    private fun <T> activeRequest(work: (DebugSnapshot) -> T): CompletableFuture<T> =
        request { synchronized(lock) { work(snapshot ?: throw badRequest("Attach to an active Sarga run first.")) } }

    private fun command(
        previous: DebugSnapshot,
        action: String,
        thread: String? = null,
        singleThread: Boolean? = null,
        frame: String? = null,
        expression: String? = null,
        breakpoints: BreakpointUpdate? = null,
        granularity: String? = null,
        variablesReference: String? = null,
    ): DebugSnapshot {
        if (singleThread == true && "single-thread" !in previous.capabilities.supported()) {
            throw badRequest("The native debugger does not support isolated thread control.")
        }
        val next =
            execution
                .debug(
                    DebugCommand(
                        previous.run,
                        action,
                        frame,
                        null,
                        expression,
                        previous.revision,
                        previous.sessionId,
                        thread,
                        singleThread,
                        breakpoints,
                        granularity,
                        variablesReference,
                    ),
                ).accept()
        update(next)
        return next
    }

    private fun observe(start: DebugSnapshot) {
        if ("debug.observe" !in start.capabilities.supported() || observation != null) return
        val tracked = execution.observeDebug(DebugSessionRef(start.run, start.sessionId))
        observation = tracked
        executor.execute {
            try {
                tracked.events().use { stream ->
                    val events = stream.iterator()
                    while (events.hasNext()) {
                        val event = events.next()
                        synchronized(lock) {
                            if (closed || observation !== tracked) return@execute
                            if (event.operationId != tracked.id) throw badRequest("The SDK returned another event stream.")
                            val reported = (event.terminal as? Result.Success)?.value ?: event.snapshot
                            val terminalDiagnostics = (event.terminal as? Result.Failure)?.diagnostics.orEmpty()
                            if (event.phase != OperationPhase.CANCELLED) {
                                (event.diagnostics + terminalDiagnostics).distinct().forEach(::output)
                                if (reported != null) update(reported, observed = true)
                            }
                            if (event.terminal != null) return@execute
                        }
                    }
                }
                synchronized(lock) {
                    if (observation === tracked) output(observationFailure("The SDK closed runtime events without a result."))
                }
            } catch (failure: Exception) {
                synchronized(lock) {
                    if (observation === tracked) {
                        runCatching { tracked.cancel() }
                        output(observationFailure(failure.message ?: "Runtime event streaming failed."))
                    }
                }
            } finally {
                synchronized(lock) {
                    if (observation === tracked) observation = null
                }
            }
        }
    }

    private fun cancelObservation() {
        val active = observation
        observation = null
        active?.let { runCatching { it.cancel() } }
    }

    private fun update(next: DebugSnapshot, observed: Boolean = false) {
        val previous = snapshot
        if (previous != null && (previous.run != next.run || previous.sessionId != next.sessionId ||
                previous.revision > next.revision)) return
        val previousThreads = handles.threadIds
        snapshot = next
        handles.update(next)
        next.diagnostics.forEach(::output)
        if (!configured) return
        CheckpointOutput.publish(client, previous, next)
        if (previous?.capabilities != next.capabilities) {
            client.capabilities(capabilitiesChanged(next.capabilities, ownership.canTerminate))
            CheckpointOutput.publishAccess(client, next)
        }
        if (next.mode == "exited" || next.mode == "terminated") {
            next.exitCode?.let { code -> client.exited(ExitedEventArguments().apply { exitCode = code }) }
            closed = true
            cancelObservation()
            snapshot = null
            handles.clear()
            client.terminated(TerminatedEventArguments())
        } else {
            threadEvents(previousThreads)
            if (next.inspectable() && (previous?.revision != next.revision || previous.mode != next.mode)) {
                stopped(next)
            } else if (observed && previous?.inspectable() == true && next.mode == "running") {
                val thread = previous.stoppedThreadId?.let(previousThreads::get) ?: previousThreads.values.singleOrNull()
                thread?.let { id -> client.continued(ContinuedEventArguments().apply { threadId = id }) }
            } else if (invalidation && previous?.revision != next.revision) {
                client.invalidated(InvalidatedEventArguments().apply { areas = arrayOf("stacks", "variables") })
            }
        }
    }

    private fun threadEvents(previous: Map<String, Int>) {
        val current = handles.threadIds
        for (id in (previous - current.keys).values) {
            client.thread(
                ThreadEventArguments().apply {
                    reason = "exited"
                    threadId = id
                },
            )
        }
        for (id in (current - previous.keys).values) {
            client.thread(
                ThreadEventArguments().apply {
                    reason = "started"
                    threadId = id
                },
            )
        }
    }

    private fun stopped(next: DebugSnapshot) {
        client.stopped(
            StoppedEventArguments().apply {
                reason = next.stopReason ?: "pause"
                threadId = next.stoppedThreadId?.let(handles::threadId)
                allThreadsStopped = next.allThreadsStopped
            },
        )
    }

    private fun output(diagnostic: Diagnostic) {
        client.output(
            OutputEventArguments().apply {
                category = if (diagnostic.severity == "error") "stderr" else "console"
                output = "${diagnostic.code}: ${diagnostic.message}\n"
                (diagnostic.authored ?: diagnostic.native)?.let { sourceFiles?.coordinates(it) }?.let {
                    source = it.source
                    line = it.from.line
                    column = it.from.column
                }
            },
        )
    }

    private fun frame(frame: DebugFrame): StackFrame =
        StackFrame().apply {
            id = handles.frameId(frame)
            val evidence = frame.sourceEvidence?.takeIf { it.unitId == "unreal.blueprint" }
            name = evidence?.let { "${frame.title} (${it.nativeInputId})" } ?: frame.title
            val authored = frame.authored?.let { sourceFiles?.coordinates(it) }
            val position = authored ?: frame.native?.let { sourceFiles?.coordinates(it) }
            if (position == null) {
                line = 0
                column = 0
            } else {
                line = position.from.line
                column = position.from.column
                source =
                    position.source.apply {
                        origin = if (authored != null) "Authored Sarga source" else "Native source"
                    }
                endLine = position.to.line
                endColumn = position.to.column
            }
        }

    private fun thread(id: Int): String = handles.nativeThread(id) ?: throw badRequest("Select a current runtime thread.")

    private fun <T> request(work: () -> T): CompletableFuture<T> = CompletableFuture.supplyAsync({
        try {
            work()
        } catch (failure: IllegalArgumentException) {
            throw badRequest(failure.message ?: "Invalid debugger arguments.")
        }
    }, executor)

    private fun <T> page(items: List<T>, start: Int, count: Int): List<T> {
        if (start < 0 || count < 0) throw badRequest("Choose a valid debugger result range.")
        val available = items.drop(start)
        return if (count == 0) available else available.take(count)
    }

    private fun <T> Result<T>.accept(): T = when (this) {
        is Result.Success -> value
        is Result.Failure -> throw sdkError(diagnostics)
    }

    private class DapStartup(
        val requestId: Int?,
        private val target: TargetRef,
    ) {
        var operation: Operation<DebugSnapshot>? = null
        var cancelled = false
        var reported: DebugSnapshot? = null
            private set

        fun checkActive(closed: Boolean) {
            if (cancelled || closed) throw cancelled()
        }

        fun record(
            operationId: String,
            event: OperationEvent<DebugSnapshot>,
        ) {
            if (event.operationId != operationId) throw badRequest("The SDK returned events for a different operation.")
            val snapshot = (event.terminal as? Result.Success)?.value ?: event.snapshot ?: return
            if (snapshot.run.build.target != target) {
                throw badRequest("The SDK returned a debugger session for another target.")
            }
            reported = snapshot
        }

        fun terminal(event: OperationEvent<DebugSnapshot>): Result<DebugSnapshot>? {
            if (event.phase == OperationPhase.CANCELLED) throw cancelled()
            return event.terminal
        }
    }
}

private enum class RunOwnership(
    val canTerminate: Boolean,
    val stopOnClose: Boolean,
) {
    ATTACHED(false, false),
    ADAPTER(true, true),
    EDITOR(true, false),
}

private fun progressStarted(
    id: String,
    title: String,
    requestSequence: Int?,
): ProgressStartEventArguments =
    ProgressStartEventArguments().apply {
        progressId = id
        this.title = title
        requestId = requestSequence
        cancellable = true
    }

private fun progressUpdated(
    id: String,
    stage: String,
    percent: Int?,
): ProgressUpdateEventArguments =
    ProgressUpdateEventArguments().apply {
        progressId = id
        message = stage
        percentage = percent?.coerceIn(0, DAP_PROGRESS_MAX)?.toDouble()
    }

private fun capabilitiesChanged(
    available: CapabilitySet,
    ownsRun: Boolean,
): CapabilitiesEventArguments =
    CapabilitiesEventArguments().apply {
        capabilities = capabilities(available.supported(), ownsRun)
    }

private fun capabilities(available: Set<String>, ownsRun: Boolean) = Capabilities().apply {
    supportsConfigurationDoneRequest = true
    supportsCancelRequest = true
    supportsConditionalBreakpoints = "breakpoints.replace" in available && "breakpoints.conditional" in available
    supportsHitConditionalBreakpoints = "breakpoints.replace" in available && "breakpoints.hit-count" in available
    supportsLogPoints = "breakpoints.replace" in available && "breakpoints.log" in available
    supportsEvaluateForHovers = "evaluate.hover" in available
    supportsSingleThreadExecutionRequests = "single-thread" in available
    supportsSteppingGranularity = "stepping-granularity" in available
    supportsTerminateRequest = ownsRun
}

private const val DAP_PROGRESS_MAX = 100

private object DisconnectedEditor : IDebugProtocolClient

private fun unavailableScope() = badRequest("The debugger frame or variable reference is stale. Inspect the current stopped revision.")

private fun observationFailure(message: String) = Diagnostic("debug.observe", "error", message, null, null, null)

private fun CapabilitySet.supported(): Set<String> = available - unavailable.keys

private fun badRequest(message: String) = ResponseErrorException(ResponseError(ResponseErrorCode.RequestFailed, message, null))

private fun cancelled() = ResponseErrorException(ResponseError(ResponseErrorCode.RequestCancelled, "The debugger request was cancelled.", null))

private fun sdkError(diagnostics: List<Diagnostic>) = ResponseErrorException(ResponseError(
    ResponseErrorCode.RequestFailed,
    diagnostics.joinToString("\n") { "${it.code}: ${it.message}" }.ifBlank { "The Sarga SDK rejected the debugger request." },
    diagnostics,
))

private fun processEvent(
    run: RunRef,
    ownsRun: Boolean,
): ProcessEventArguments =
    ProcessEventArguments().apply {
        name = run.nativeBinding?.roleId ?: run.role
        startMethod = if (ownsRun) ProcessEventArgumentsStartMethod.LAUNCH else ProcessEventArgumentsStartMethod.ATTACH
        systemProcessId = run.processId.toIntOrNull()?.takeIf { it > 0 }
    }
