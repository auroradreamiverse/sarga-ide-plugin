package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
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
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.PROJECT)
internal class IntellijRunDebugViews(private val project: Project) {
    private val requests get() = project.service<IntellijRequests>()
    private val projects get() = project.service<IntellijProjectActions>()
    private val views get() = project.service<IntellijEvidenceViews>()
    private val runInputs get() = IntellijRunSelection(requests)
    private val runs = ConcurrentHashMap<Pair<String, String>, RunRef>()
    private val inspection by lazy { IntellijRuntimeInspection(requests, views) }

    suspend fun build(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val selection = IntellijBuildChoices(requests).choose(target) { runInputs.buildRequest(target, null) } ?: return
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

    suspend fun buildAndRun(file: VirtualFile?, debug: Boolean) {
        val target = projects.activeTarget(file) ?: return
        val destination = runInputs.destination(target, legacyOnly = debug) ?: return
        val build = runInputs.buildRequest(target, destination) ?: return
        val launch = runInputs.launch(target, destination, debug, action = build.declaredAction) ?: return
        if (debug) {
            val role = launch.roles.single()
            val debugGrant = requests.review(target.workspace, "debug.attach", target.graphFingerprint,
                "Debug ${target.target} on ${destination.id} as $role?") ?: return
            val request = DebugLaunch(BuildRunRequest(build, launch, debugGrant), role)
            SargaDebugProcess.start(project, target, request, "launch")
        } else {
            run("Build and run ${target.target}", BuildRunRequest(build, launch), SargaWorkflowServer::buildAndRun)
        }
    }

    suspend fun configured(selection: ConfiguredRun, console: ConsoleView): Boolean {
        val project = projects.currentProject(null)
        val candidates = project.targets.map { it.ref }.filter {
            (selection.module.isBlank() || it.module == selection.module) &&
                (selection.target.isBlank() || it.target == selection.target)
        }
        check(candidates.isNotEmpty()) { "The configured Sarga module and target are unavailable." }
        val target = project.active?.takeIf { it in candidates } ?: candidates.singleOrNull()
            ?: requests.choose("Sarga Target", candidates) { "${it.module} · ${it.target}" } ?: return false
        val selectedRole = selection.role.takeUnless(String::isBlank)
        val destination = runInputs.destination(target, selection.destination, role = selectedRole) ?: return false
        val build = runInputs.buildRequest(target, destination, selection.action) ?: return false
        val launch =
            runInputs.launch(target, destination, false, selectedRole = selection.role, action = build.declaredAction)
                ?: return false
        val result =
            observeRun(
                "Build and run ${target.target}",
                BuildRunRequest(build, launch),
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
        SargaDebugProcess.start(project, target, DebugRequest(run, null, run.build.identity, grant), "attach")
    }

    suspend fun stop() {
        requests.requireTrust()
        val run = chooseRun() ?: return
        requests.query<Unit>(run, SargaWorkflowServer::stop)
        runs.remove(run.id to run.role)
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
            runInputs.launch(target, destination, false, ref, inputs = inputs)?.let { selection ->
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
        title: String, selection: Any, console: ConsoleView, send: SargaWorkflowServer.(com.google.gson.JsonElement) ->
            java.util.concurrent.CompletableFuture<com.google.gson.JsonObject>,
    ): RunSession {
        val complete = requests.run<RunSession>(title, selection, { progress ->
            render(console, progress)
            val snapshot = progress.snapshot?.let { decode<RunSession>(it) }
            if (snapshot != null) record(console, snapshot)
        }, send)
        record(console, complete)
        return complete
    }

    private fun record(console: ConsoleView, session: RunSession) {
        for (role in session.roles) {
            if (runs.put(role.id to role.role, role) != role) {
                console.print("${runLabel(role)}\n", ConsoleViewContentType.SYSTEM_OUTPUT)
            }
        }
        session.installReceiptId?.let { console.print("Install receipt · $it\n", ConsoleViewContentType.SYSTEM_OUTPUT) }
        session.nativeState?.let { console.print("Runtime state · $it\n", ConsoleViewContentType.SYSTEM_OUTPUT) }
        session.readiness?.let { console.print("Runtime readiness · $it\n", ConsoleViewContentType.SYSTEM_OUTPUT) }
        session.liveLogs.forEach { console.print("$it\n", ConsoleViewContentType.NORMAL_OUTPUT) }
        session.logs.forEach { views.receipt(console, it) }
    }

    private fun render(console: ConsoleView, event: SargaProgress) {
        console.print("${event.stage}\n", ConsoleViewContentType.SYSTEM_OUTPUT)
        event.outputs.forEach { views.receipt(console, it) }
        event.diagnostics.forEach {
            console.print("${it.code} · ${it.message}\n", ConsoleViewContentType.ERROR_OUTPUT)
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

internal data class DebugLaunch(val request: BuildRunRequest, val role: String)
