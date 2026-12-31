package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.application.EDT
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.PROJECT)
internal class IntellijRunDebugViews(private val project: Project) {
    private val requests get() = project.service<IntellijRequests>()
    private val projects get() = project.service<IntellijProjectActions>()
    private val views get() = project.service<IntellijEvidenceViews>()
    private val runInputs get() = IntellijRunSelection(requests)
    private val runs = ConcurrentHashMap<Pair<String, String>, RunRef>()
    private val inventoryRuns = ConcurrentHashMap<Pair<String, String>, RunRef>()
    private val installations = ConcurrentHashMap.newKeySet<String>()
    private val execution by lazy { IntellijExecutionProgress(project, requests) }
    private val inspection by lazy { IntellijRuntimeInspection(requests, views) }

    suspend fun results(workflow: IntellijWorkflowChoice) {
        val run = checkNotNull(workflow.run) { "Select the exact Sarga run role." }
        val evidence = checkNotNull(workflow.runResults) { "Sarga did not report Results for this run role." }
        inspection.showResults(run, evidence, project.service<IntellijScopedResults>())
    }

    suspend fun runtime(action: String, candidate: IntellijActionCandidate) {
        candidate.diagnostic?.let { error(it.description()) }
        val workflow = checkNotNull(candidate.workflow) { "Select the exact Sarga runtime action." }
        inspection.contextual(action, workflow)
    }

    private suspend fun results(run: RunRef) {
        val target = checkNotNull(run.build.target) { "The run does not identify a Sarga target." }
        val subject = IntellijActionSubject(workflow = IntellijWorkflowSelection(run = run))
        val context = requests.actionContext(IntellijActionSelection(subject, target.workspace))
        val action = checkNotNull(context.actions.singleOrNull { it.id == "run.results" }) {
            "Sarga no longer offers Results for this run role."
        }
        action.diagnostic?.let { error(it.description()) }
        val choice = checkNotNull(action.candidates.singleOrNull { it.workflow?.run == run }) {
            "Sarga returned a different run selection."
        }
        choice.diagnostic?.let { error(it.description()) }
        results(checkNotNull(choice.workflow))
    }

    suspend fun build(
        target: TargetRef,
        action: BuildAction?,
        role: String?,
        destinationId: String? = null,
        validate: suspend () -> Unit = {},
    ) {
        val choices = IntellijBuildChoices(requests)
        val selection =
            if (action == null) {
                choices.choose(target) { runInputs.buildRequest(target, null) }
            } else {
                val selected = role ?: action.roles.singleOrNull() ?: requests.choose("Sarga Build Role", action.roles) { it }
                choices.review(target, action, destinationId, selected ?: return)
            } ?: return
        validate()
        buildOutput(selection)
    }

    suspend fun buildOutput(
        selection: BuildRequest,
        showConsole: Boolean = true,
        observe: (SargaProgress) -> Unit = {},
    ): BuildOutput {
        val console = if (showConsole) views.console("Build ${selection.target.target}") else null
        val published = ConcurrentHashMap.newKeySet<ArtefactRef>()
        val result =
            execution.run<BuildOutput>(
                "Building Sarga target",
                selection.target,
                selection,
                { progress ->
                    observe(progress)
                    if (console != null) {
                        val update = progress.copy(outputs = progress.outputs.filter(published::add))
                        render(console, update)
                    }
                },
                SargaWorkflowServer::build,
            )
        if (console != null) {
            result.produced.filter(published::add).forEach { receipt -> views.receipt(console, receipt) }
            val product =
                if (result.primary?.launch == null) "Build output without a launch entry" else "Launchable build"
            val state = if (result.reused) "reused" else "completed"
            val message = "$product · $state · ${selection.role} · ${selection.action}\n"
            console.print(message, ConsoleViewContentType.SYSTEM_OUTPUT)
        }
        return result
    }

    suspend fun contextual(
        action: IntellijExecutionAction,
        scope: IntellijActionScope,
        choice: IntellijActionCandidate,
        anchor: IntellijActionAnchor,
    ) {
        check(!choice.requiresGradlePreparation) { "Prepare the selected Sarga target before continuing." }
        choice.diagnostic?.let { error(it.description()) }
        val savedGame = action == IntellijExecutionAction.RUN_SAVED_BUILD && choice.evidence?.ref != null
        if (action in setOf(IntellijExecutionAction.RUN_GAME, IntellijExecutionAction.DEBUG_GAME) || savedGame) {
            val target = checkNotNull(choice.target) { "Select the target that owns this Sarga action." }
            val validate = suspend { requireCurrentSource(action, scope, choice, anchor) }
            val destinationId = choice.destination?.id ?: configuredDestination(target)
            val view =
                IntellijGameRunLaunch(project, target, choice, execution, validate, ::stop, ::detach) { session ->
                    recordSession(null, session)
                }
            val debug: (suspend (BuildRunRequest, (SargaProgress) -> Unit, IntellijDebuggerObserver) -> Unit)? =
                if (action == IntellijExecutionAction.DEBUG_GAME) {
                    { request, observe, report ->
                        val mode = requests.choose("Sarga Debugger Startup", DebugStartup.entries, DebugStartup::label)
                        if (mode !=
                            null
                        ) {
                            debugEntry(request, mode, choice.nativeEntryLocation, report, observe, validate)
                        }
                    }
                } else {
                    null
                }
            view.open(
                destinationId.takeUnless(String::isBlank),
                debug,
                ::attach,
                inspection.gameplay,
            ) { adoption, report ->
                adoptStopped(target, adoption, report = report)
            }
            return
        }
        when (action.kind) {
            IntellijExecutionAction.Kind.PROGRESS -> showProgress(choice)
            IntellijExecutionAction.Kind.CANCEL -> {
                requests.requireTrust()
                val operation = checkNotNull(choice.workflow?.active)
                requests.query<Unit>(mapOf("id" to operation.id), SargaWorkflowServer::cancelOperation)
            }
            IntellijExecutionAction.Kind.LOGS -> showLogs(choice)
            else -> targetAction(action, scope, choice, anchor)
        }
    }

    private suspend fun targetAction(
        action: IntellijExecutionAction,
        scope: IntellijActionScope,
        choice: IntellijActionCandidate,
        anchor: IntellijActionAnchor,
    ) {
        val target = checkNotNull(choice.target) { "Select the target that owns this Sarga action." }
        val preferences = PropertiesComponent.getInstance(project)
        val destinationId = choice.destination?.id ?: configuredDestination(target)
        val validate = suspend { requireCurrentSource(action, scope, choice, anchor) }
        when (action.kind) {
            IntellijExecutionAction.Kind.BUILD -> {
                val destination = choice.destination?.takeIf { it.usesNativeBuild }?.id
                build(target, choice.buildAction, choice.role, destination, validate)
            }
            IntellijExecutionAction.Kind.DESTINATION -> {
                val device =
                    runInputs.destination(target, entry = choice.entryId, role = choice.role, preferredId = choice.destination?.id)
                        ?: return
                preferences.setValue(destinationKey(target), device.id)
                requests.inform("Selected ${device.id} for ${target.module} · ${target.target}.")
            }
            IntellijExecutionAction.Kind.SAVED -> {
                val launch = runInputs.contextualSavedLaunch(target, choice, destinationId) ?: return
                validate()
                run("Run saved ${target.target}", target, launch, SargaWorkflowServer::runExisting)
            }
            IntellijExecutionAction.Kind.START, IntellijExecutionAction.Kind.DEBUG -> {
                if (project.service<IntellijNativeEntries>().startFromContext(scope, action, choice, anchor)) return
                val debug = action.kind == IntellijExecutionAction.Kind.DEBUG
                val selection = runInputs.contextualBuildAndLaunch(target, choice, destinationId, debug) ?: return
                if (debug) {
                    val mode =
                        requests.choose("Sarga Debugger Startup", DebugStartup.entries, DebugStartup::label) ?: return
                    debugEntry(selection, mode, choice.reviewedSource(), anchor.reportDebugger, validate = validate)
                } else {
                    validate()
                    run("Build and run ${target.target}", target, selection, SargaWorkflowServer::buildAndRun)
                }
            }
            IntellijExecutionAction.Kind.CONTROL -> control(action, choice, target)
            else -> error("The selected Sarga action has no target workflow.")
        }
    }

    fun configuredDestination(target: TargetRef): String =
        PropertiesComponent.getInstance(project).getValue(destinationKey(target)).orEmpty()

    private suspend fun requireCurrentSource(
        action: IntellijExecutionAction,
        scope: IntellijActionScope,
        choice: IntellijActionCandidate,
        anchor: IntellijActionAnchor,
    ) {
        if (scope.source == null) return
        val message = "The authored entry or SDK action changed. Review the current Sarga action again."
        check(anchor.stillCurrent()) { message }
        if (anchor.source != null) {
            withContext(Dispatchers.EDT) { project.service<IntellijSourceActions>().currentSource(anchor) }
        }
        val selection = checkNotNull(anchor.copy(workspace = scope.workspace).request(requests)) { message }
        val current = requests.actionContext(selection)
        val offered = current.actions.singleOrNull { it.id == action.id }
        check(anchor.stillCurrent() && current.scope.source == scope.source && offered != null &&
            offered.diagnostic == null && offered.candidates.any { it.diagnostic == null && it.sameSelection(choice) }
        ) { message }
    }

    private suspend fun control(action: IntellijExecutionAction, choice: IntellijActionCandidate, target: TargetRef) {
        val run = checkNotNull(choice.workflow?.run) { "Select the exact Sarga run and role for this action." }
        check(run.build.target == target) { "The selected run belongs to a different Sarga target." }
        when (action) {
            IntellijExecutionAction.ATTACH -> attach(run)
            IntellijExecutionAction.DETACH -> detach(run)
            IntellijExecutionAction.STOP -> stop(run)
            IntellijExecutionAction.RESTART -> rerun(run)
            else -> error("The selected Sarga action is not a run control.")
        }
    }

    private suspend fun showProgress(choice: IntellijActionCandidate) {
        val operation = checkNotNull(choice.workflow?.active)
        val console = views.console("Sarga operation ${operation.id}")
        val progress = operation.progress
        if (progress != null) {
            render(console, SargaProgress(progress.stage, progress.percent, progress.outputs, progress.diagnostics, null, progress.phase))
        } else {
            console.print("Waiting for the first SDK progress event.\n", ConsoleViewContentType.SYSTEM_OUTPUT)
        }
    }

    private suspend fun showLogs(choice: IntellijActionCandidate) {
        val workflow = checkNotNull(choice.workflow)
        if (workflow.run != null) {
            inspection.showLogs(workflow)
            return
        }
        val label = checkNotNull(workflow.active).id
        val console = views.console("Sarga logs · $label")
        val links = (workflow.logUris + workflow.artefacts.map { it.uri }).distinct()
        links.forEach { views.location(console, it) }
    }

    suspend fun debugGame(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val mode = requests.choose("Sarga Debugger Startup", DebugStartup.entries, DebugStartup::label) ?: return
        val selection =
            when (mode) {
                DebugStartup.STOP_BEFORE_START -> runInputs.buildForDebug(target, ::buildOutput)
                DebugStartup.ATTACH_AFTER_START -> runInputs.buildAndLaunch(target, managedOnly = true)
            }
        selection?.let { debugEntry(it, mode) {} }
    }

    suspend fun debugEntry(
        selection: BuildRunRequest,
        mode: DebugStartup,
        source: SourceSpan? = null,
        report: IntellijDebuggerObserver? = null,
        observe: (SargaProgress) -> Unit = {},
        validate: suspend () -> Unit,
    ): Boolean {
        val target = selection.launch.target
        val role = selection.launch.roles.single()
        val detail = listOfNotNull(
            target.target,
            selection.launch.destinationId,
            role,
            selection.launch.entry,
            selection.launch.build?.identity ?: selection.build.action,
        ).joinToString(" · ")
        val grant = requests.review(target.workspace, mode.id, target.graphFingerprint, "${mode.label}?\n$detail") ?: return false
        validate()
        val reviewed = selection.copy(debugGrant = grant)
        if (mode == DebugStartup.STOP_BEFORE_START) {
            val console = views.console("Start Sarga Game for Debugging")
            val input = mapOf("request" to reviewed, "role" to role)
            val snapshot =
                execution.run<DebugSnapshot>(
                    "Starting Sarga debugger",
                    target,
                    input,
                    {
                        render(console, it)
                        observe(it)
                    },
                    SargaWorkflowServer::launchDebug,
                )
            adoptStopped(target, DebugSessionAdoption(snapshot, grant), source, report)
        } else {
            val run = startRunForDebugger(reviewed, role)
            startReviewedDebugger(run) { attachDebugger(target, run, grant, source, report) }
        }
        return true
    }

    private suspend fun adoptStopped(
        target: TargetRef,
        adoption: DebugSessionAdoption,
        source: SourceSpan? = null,
        report: IntellijDebuggerObserver? = null,
    ) {
        val run = adoption.snapshot.run
        runs[run.id to run.role] = run
        trackInventoryRun(run, true)
        startReviewedDebugger(run) { SargaDebugProcess.launch(project, target, adoption, source, report) }
    }

    private suspend fun startReviewedDebugger(run: RunRef, start: suspend () -> Unit) {
        try {
            start()
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                runCatching { stop(run) }.exceptionOrNull()?.let(failure::addSuppressed)
            }
            throw failure
        }
    }

    suspend fun configured(
        selection: ConfiguredRun,
        console: ConsoleView,
    ): Boolean {
        val project = projects.currentProject(null)
        val candidates =
            project.targets.map { it.ref }.filter {
                (selection.module.isBlank() || it.module == selection.module) &&
                    (selection.target.isBlank() || it.target == selection.target)
            }
        check(candidates.isNotEmpty()) { "The configured Sarga module and target are unavailable." }
        val target =
            project.active?.takeIf { it in candidates } ?: candidates.singleOrNull()
                ?: requests.choose("Sarga Target", candidates) { "${it.module} · ${it.target}" }
        val request = target?.let { runInputs.buildAndLaunch(it, configured = selection) } ?: return false
        return runPrepared(request, console)
    }

    suspend fun runPrepared(request: BuildRunRequest, console: ConsoleView): Boolean =
        observeRun(
            "Build and run ${request.launch.target.target}",
            request.launch.target,
            request,
            console,
            SargaWorkflowServer::buildAndRun,
        ).phase == OperationPhase.COMPLETED

    suspend fun attach() {
        val run = chooseRun() ?: return
        attach(run)
    }

    private suspend fun attach(
        run: RunRef,
        report: IntellijDebuggerObserver? = null,
    ) {
        val target = checkNotNull(run.build.target)
        val grant =
            requests.review(
                target.workspace,
                "debug.attach",
                target.graphFingerprint,
                "Attach to ${runLabel(run)}?",
            ) ?: return
        attachDebugger(target, run, grant, report = report)
    }

    private suspend fun attachDebugger(
        target: TargetRef,
        run: RunRef,
        grant: ActionGrant,
        source: SourceSpan? = null,
        report: IntellijDebuggerObserver? = null,
    ) {
        val request = DebugRequest(run, run.nativeBinding?.worldId, run.build.identity, grant)
        SargaDebugProcess.start(project, target, request, source, report)
    }

    private suspend fun startRunForDebugger(
        selection: BuildRunRequest,
        role: String,
    ): RunRef {
        val ready = CompletableDeferred<RunRef>()
        val title = "Start Sarga Game for Debugging"
        val console = views.console(title)
        val operation =
            requests.launchOperation {
                observeRun(title, selection.launch.target, selection, console, SargaWorkflowServer::buildAndRun) { session ->
                    session.debuggerRun(role)?.let(ready::complete)
                }
            }
        operation.invokeOnCompletion { failure ->
            if (!ready.completeExceptionally(
                    failure ?: IllegalStateException("The SDK did not start the reviewed debugger role."),
                ) &&
                failure != null && failure !is CancellationException
            ) {
                console.print("${failure.message ?: "Sarga game run failed."}\n", ConsoleViewContentType.ERROR_OUTPUT)
            }
        }
        return try {
            ready.await()
        } catch (cancelled: CancellationException) {
            operation.cancel()
            throw cancelled
        }
    }

    suspend fun detach(run: RunRef) {
        requests.requireTrust()
        if (!SargaDebugProcess.detach(project, run)) requests.query<Unit>(run, SargaWorkflowServer::detachDebug)
    }

    suspend fun stop() {
        requests.requireTrust()
        val run = chooseRun() ?: return
        stop(run)
    }

    suspend fun stop(run: RunRef) {
        requests.requireTrust()
        requests.query<Unit>(run, SargaWorkflowServer::stop)
        runs.remove(run.id to run.role)
        trackInventoryRun(run, false)
    }

    suspend fun rerun() {
        val run = chooseRun() ?: return
        rerun(run)
    }

    private suspend fun rerun(run: RunRef) {
        val target = checkNotNull(run.build.target)
        val grant =
            requests.review(
                target.workspace,
                "run",
                target.graphFingerprint,
                "Rerun ${run.build.identity} on ${runLabel(run)}?",
            ) ?: return
        run("Rerun ${target.target}", target, Confirmed(run, grant), SargaWorkflowServer::rerun)
    }

    private suspend fun run(
        title: String, target: TargetRef, selection: Any, send: SargaWorkflowServer.(com.google.gson.JsonElement) ->
            java.util.concurrent.CompletableFuture<com.google.gson.JsonObject>,
    ) {
        observeRun(title, target, selection, views.console(title), send)
    }

    private suspend fun observeRun(
        title: String,
        target: TargetRef,
        selection: Any,
        console: ConsoleView,
        send: SargaWorkflowServer.(com.google.gson.JsonElement) ->
        java.util.concurrent.CompletableFuture<com.google.gson.JsonObject>,
        observe: (RunSession) -> Unit = {},
    ): RunSession {
        val complete =
            execution.run<RunSession>(title, target, selection, { progress ->
                render(console, progress)
                val snapshot = progress.snapshot?.let { decode<RunSession>(it) }
                if (snapshot != null) {
                    recordSession(console, snapshot)
                    observe(snapshot)
                }
            }, send)
        recordSession(console, complete)
        return complete
    }

    /** Applies a decoded SDK snapshot to the console and the active-role inventory. */
    internal fun recordSession(
        console: ConsoleView?,
        session: RunSession,
    ) {
        for (role in session.roles) {
            trackInventoryRun(role, session.phase == OperationPhase.RUNNING)
            if (runs.put(role.id to role.role, role) != role) {
                console?.print("Process started · ${runLabel(role)}\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                console?.printHyperlink(
                    "View Run Results · ${role.role}",
                    HyperlinkInfo { requests.action { results(role) } },
                )
                console?.print("\n", ConsoleViewContentType.SYSTEM_OUTPUT)
            }
        }
        if (console == null) return
        session.installReceiptId?.takeIf(installations::add)?.let { id ->
            val install = session.installation
            val evidence = listOfNotNull(id, install?.applicationId, install?.nativeDeviceId, install?.destinationId)
            console.print("Install receipt · ${evidence.joinToString(" · ")}\n", ConsoleViewContentType.SYSTEM_OUTPUT)
        }
        session.nativeState?.let { console.print("Runtime state · $it\n", ConsoleViewContentType.SYSTEM_OUTPUT) }
        session.readiness?.let { console.print("Runtime readiness · $it\n", ConsoleViewContentType.SYSTEM_OUTPUT) }
        val roles = session.roles.joinToString { it.role }
        if (session.liveLogs.isNotEmpty() || session.logs.isNotEmpty()) {
            val scope = if (session.roles.size == 1) "Runtime logs · $roles" else "Shared runtime logs · $roles"
            console.print("$scope\n", ConsoleViewContentType.SYSTEM_OUTPUT)
            session.liveLogs.forEach { views.location(console, it) }
            session.logs.forEach { views.receipt(console, it) }
        }
    }

    fun activeOperations(target: TargetRef): List<IntellijActiveExecution> = execution.active(target)

    fun activeRuns(target: TargetRef): List<RunRef> =
        inventoryRuns.values.filter { run ->
            val owner = run.build.target ?: return@filter false
            owner.workspace.root == target.workspace.root && owner.module == target.module && owner.target == target.target
        }.sortedBy(::runLabel)

    private fun trackInventoryRun(run: RunRef, active: Boolean) {
        val target = run.build.target ?: return
        val key = run.id to run.role
        val changed = if (active) inventoryRuns.put(key, run) != run else inventoryRuns.remove(key) != null
        if (changed && !project.isDisposed) {
            project.messageBus.syncPublisher(IntellijInventoryListener.TOPIC).activeRunsChanged(target)
        }
    }

    private fun render(
        console: ConsoleView,
        event: SargaProgress,
    ) {
        val stage =
            if (event.stage == "build-output") {
                if (event.phase == OperationPhase.REUSED) "Build reused" else "Build completed"
            } else {
                event.stage
            }
        val status = event.progress?.let { "$stage · $it%" } ?: stage
        console.print("$status\n", ConsoleViewContentType.SYSTEM_OUTPUT)
        event.outputs.forEach { views.receipt(console, it) }
        event.diagnostics.forEach {
            val channel =
                if (event.phase != OperationPhase.CANCELLED && it.severity == "error") {
                    ConsoleViewContentType.ERROR_OUTPUT
                } else {
                    ConsoleViewContentType.SYSTEM_OUTPUT
                }
            console.print("${it.code} · ${it.message}\n", channel)
        }
    }

    private suspend fun chooseRun(): RunRef? =
        requests.choose("Sarga Runtime Role", runs.values.sortedBy(::runLabel), ::runLabel)
}

private fun destinationKey(target: TargetRef): String =
    "sarga.runDestination.${wireJson.toJson(listOf(target.workspace.root, target.module, target.target))}"

private fun runLabel(run: RunRef): String {
    val native = run.nativeBinding
    return listOfNotNull(
        native?.roleId ?: run.role,
        native?.destinationId ?: run.destinationId,
        native?.worldId,
        "process ${run.processId}",
    ).joinToString(" · ")
}

internal enum class DebugStartup(val id: String, val label: String) {
    STOP_BEFORE_START("debug.launch", "Stop before game starts"),
    ATTACH_AFTER_START("debug.attach", "Attach after startup"),
    ;

    companion object {
        fun forId(id: String?): DebugStartup? = entries.firstOrNull { it.id == id }
    }
}

internal fun RunSession.debuggerRun(role: String): RunRef? =
    if (phase == OperationPhase.RUNNING && readiness in setOf("ready", "unavailable")) {
        roles.singleOrNull { it.role == role && it.sdkReview != null }
    } else {
        null
    }
