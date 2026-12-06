package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
    private val inspection by lazy { IntellijRuntimeInspection(requests, views) }

    suspend fun build(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        build(target, action = null, role = null)
    }

    suspend fun build(target: TargetRef, action: BuildAction?, role: String?) {
        val choices = IntellijBuildChoices(requests)
        val selection =
            if (action != null) choices.review(target, action, destinationId = null, role = role)
            else choices.choose(target) { runInputs.buildRequest(target, null) }
        if (selection == null) return
        val output = views.console("Build ${target.target}")
        val published = ConcurrentHashMap.newKeySet<ArtefactRef>()
        val result =
            requests.run<BuildOutput>(
                "Building Sarga target",
                selection,
                { render(output, it.copy(outputs = it.outputs.filter(published::add))) },
                SargaWorkflowServer::build,
            )
        result.produced.filter(published::add).forEach { views.receipt(output, it) }
    }

    suspend fun buildAndRun(
        file: VirtualFile?,
        debug: Boolean,
    ) {
        val target = projects.activeTarget(file) ?: return
        val modes = listOf("debug.launch" to "Stop before game starts", "debug.attach" to "Attach after startup")
        val mode = if (debug) requests.choose("Sarga Debugger Startup", modes) { it.second } else null
        val selection =
            when (mode?.first) {
                "debug.launch" -> {
                    runInputs.buildForDebug(target) { build ->
                        val output = views.console("Build ${target.target}")
                        requests.run<BuildOutput>(
                            "Building Sarga target",
                            build,
                            { render(output, it) },
                            SargaWorkflowServer::build,
                        )
                    }
                }

                "debug.attach" -> {
                    runInputs.buildAndLaunch(target, managedOnly = true)
                }

                else -> {
                    if (debug) null else runInputs.buildAndLaunch(target)
                }
            } ?: return
        if (mode != null) {
            val role = selection.launch.roles.single()
            val detail =
                listOfNotNull(
                    target.target,
                    selection.launch.destinationId,
                    role,
                    selection.launch.build?.identity,
                ).joinToString(" · ")
            val grant =
                requests.review(target.workspace, mode.first, target.graphFingerprint, "${mode.second}?\n$detail")
            if (grant != null) {
                val reviewed = selection.copy(debugGrant = grant)
                if (mode.first == "debug.launch") {
                    val input = mapOf("request" to reviewed, "role" to role)
                    val stopped =
                        requests.run<DebugSnapshot>(
                            "Starting Sarga debugger",
                            input,
                            send = SargaWorkflowServer::launchDebug,
                        )
                    val run = stopped.run
                    runs[run.id to run.role] = run
                    trackInventoryRun(run, true)
                    SargaDebugProcess.launch(project, target, DebugSessionAdoption(stopped, grant))
                } else {
                    val run = startRunForDebugger(reviewed, role)
                    attachDebugger(target, run, grant)
                }
            }
        } else {
            run("Build and run ${target.target}", selection, SargaWorkflowServer::buildAndRun)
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
        val result =
            observeRun(
                "Build and run ${target.target}",
                request,
                console,
                SargaWorkflowServer::buildAndRun,
            )
        return result.phase == OperationPhase.COMPLETED
    }

    suspend fun launchSaved(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        launchSaved(target)
    }

    suspend fun attach() {
        val run = chooseRun() ?: return
        val target = checkNotNull(run.build.target)
        val grant =
            requests.review(
                target.workspace,
                "debug.attach",
                target.graphFingerprint,
                "Attach to ${runLabel(run)}?",
            ) ?: return
        attachDebugger(target, run, grant)
    }

    private suspend fun attachDebugger(
        target: TargetRef,
        run: RunRef,
        grant: ActionGrant,
    ) {
        val request = DebugRequest(run, run.nativeBinding?.worldId, run.build.identity, grant)
        SargaDebugProcess.start(project, target, request)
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
                observeRun(title, selection, console, SargaWorkflowServer::buildAndRun) { session ->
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

    suspend fun stop() {
        requests.requireTrust()
        val run = chooseRun() ?: return
        requests.query<Unit>(run, SargaWorkflowServer::stop)
        runs.remove(run.id to run.role)
        trackInventoryRun(run, false)
    }

    suspend fun rerun() {
        val run = chooseRun() ?: return
        val target = checkNotNull(run.build.target)
        val grant =
            requests.review(
                target.workspace,
                "run",
                target.graphFingerprint,
                "Rerun ${run.build.identity} on ${runLabel(run)}?",
            ) ?: return
        run("Rerun ${target.target}", Confirmed(run, grant), SargaWorkflowServer::rerun)
    }

    suspend fun inspect(
        file: VirtualFile?,
        capture: Boolean,
    ) {
        val run = if (capture || runs.isNotEmpty()) chooseRun() ?: return else null
        val target = run?.build?.target ?: projects.activeTarget(file) ?: return
        inspection.show(run, target, capture)
    }

    private suspend fun launchSaved(target: TargetRef) {
        val builds =
            readSavedArtefacts(requests, target).filter(ArtefactView::isAvailable).map { it.ref }.filter {
                it.launch != null || (it.receiptId == null && it.format in setOf("jar", "splan"))
            }
        check(builds.isNotEmpty()) { "Build a launchable Sarga archive first." }
        val ref = requests.choose("Exact Saved Build", builds) { "${it.format} · ${it.identity} · ${it.uri}" } ?: return
        val inputs = runInputs.launchInputs(ref) ?: return
        val destination = runInputs.destination(target, build = ref, entry = inputs.entry, role = inputs.role)
        if (destination != null) {
            runInputs.launch(target, destination, ref, inputs = inputs)?.let { selection ->
                run("Run saved ${target.target}", selection, SargaWorkflowServer::runExisting)
            }
        }
    }

    private suspend fun run(
        title: String, selection: Any, send: SargaWorkflowServer.(com.google.gson.JsonElement) ->
            java.util.concurrent.CompletableFuture<com.google.gson.JsonObject>,
    ) {
        observeRun(title, selection, views.console(title), send)
    }

    private suspend fun observeRun(
        title: String,
        selection: Any,
        console: ConsoleView,
        send: SargaWorkflowServer.(com.google.gson.JsonElement) ->
        java.util.concurrent.CompletableFuture<com.google.gson.JsonObject>,
        observe: (RunSession) -> Unit = {},
    ): RunSession {
        val complete =
            requests.run<RunSession>(title, selection, { progress ->
                render(console, progress)
                val snapshot = progress.snapshot?.let { decode<RunSession>(it) }
                if (snapshot != null) {
                    record(console, snapshot)
                    observe(snapshot)
                }
            }, send)
        record(console, complete)
        return complete
    }

    private fun record(
        console: ConsoleView,
        session: RunSession,
    ) {
        for (role in session.roles) {
            trackInventoryRun(role, session.phase == OperationPhase.RUNNING)
            if (runs.put(role.id to role.role, role) != role) {
                console.print("${runLabel(role)}\n", ConsoleViewContentType.SYSTEM_OUTPUT)
            }
        }
        session.installReceiptId?.takeIf(installations::add)?.let { id ->
            val install = session.installation
            val evidence = listOfNotNull(id, install?.applicationId, install?.nativeDeviceId, install?.destinationId)
            console.print("Install receipt · ${evidence.joinToString(" · ")}\n", ConsoleViewContentType.SYSTEM_OUTPUT)
        }
        session.nativeState?.let { console.print("Runtime state · $it\n", ConsoleViewContentType.SYSTEM_OUTPUT) }
        session.readiness?.let { console.print("Runtime readiness · $it\n", ConsoleViewContentType.SYSTEM_OUTPUT) }
        session.liveLogs.forEach { views.location(console, it) }
        session.logs.forEach { views.receipt(console, it) }
    }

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
        console.print("${event.stage}\n", ConsoleViewContentType.SYSTEM_OUTPUT)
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

    private fun runLabel(run: RunRef): String {
        val native = run.nativeBinding
        return listOfNotNull(
            native?.roleId ?: run.role,
            native?.destinationId ?: run.destinationId,
            native?.worldId,
            "process ${run.processId}",
        ).joinToString(" · ")
    }

    private suspend fun chooseRun(): RunRef? =
        requests.choose("Sarga Runtime Role", runs.values.sortedBy(::runLabel), ::runLabel)
}

internal fun RunSession.debuggerRun(role: String): RunRef? =
    if (phase == OperationPhase.RUNNING && readiness in setOf("ready", "unavailable")) {
        roles.singleOrNull { it.role == role && it.sdkReview != null }
    } else {
        null
    }
