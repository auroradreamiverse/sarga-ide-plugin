package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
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
    private val runs = ConcurrentHashMap<String, RunRef>()

    suspend fun build(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val selection = buildRequest(target, null) ?: return
        val output = views.console("Build ${target.target}")
        val result = requests.run<BuildOutput>("Building Sarga target", selection, { render(output, it) }, SargaWorkflowServer::build)
        result.produced.forEach { views.receipt(output, it) }
    }

    suspend fun buildAndRun(file: VirtualFile?, debug: Boolean) {
        val target = projects.activeTarget(file) ?: return
        val destination = destination(target) ?: return
        val launch = launch(target, destination, debug) ?: return
        val build = buildRequest(target, destination) ?: return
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
        val destination = destination(target, selection.destination) ?: return false
        val build = buildRequest(target, destination, selection.action) ?: return false
        val launch = launch(target, destination, false, selectedRole = selection.role) ?: return false
        val result = observeRun("Build and run ${target.target}", BuildRunRequest(build, launch), console, SargaWorkflowServer::buildAndRun)
        return result.phase == OperationPhase.COMPLETED
    }

    suspend fun launchSaved(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        launchSaved(target, null)
    }

    suspend fun example(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val search = requests.text("Search Sarga Examples", "Search for an SDK example") ?: return
        val entries = requests.query<Page<DocumentationEntry>>(DocQuery(target, null, search, null), SargaWorkflowServer::searchDocumentation)
        val example = requests.choose("Sarga Example", entries.items.flatMap { it.examples }) {
            "${it.id} · ${it.source.uri}"
        } ?: return
        val entry = example.entry
        val choices = if (entry == null) listOf("Open Source") else listOf("Open Source", "Run Example")
        when (requests.choose(example.id, choices) { it }) {
            "Open Source" -> views.open(example.source.uri)
            "Run Example" -> {
                val errors = example.prerequisites.filter { it.severity == "error" }
                check(errors.isEmpty()) { errors.joinToString("\n") { it.message } }
                launchSaved(example.target, entry)
            }
        }
    }

    suspend fun attach() {
        val run = chooseRun() ?: return
        val target = checkNotNull(run.build.target)
        val grant = requests.review(target.workspace, "debug.attach", target.graphFingerprint,
            "Attach to ${run.role} on ${run.destinationId} (process ${run.processId})?") ?: return
        SargaDebugProcess.start(project, target, DebugRequest(run, null, run.build.identity, grant), "attach")
    }

    suspend fun stop() {
        requests.requireTrust()
        val run = chooseRun() ?: return
        requests.query<Unit>(run, SargaWorkflowServer::stop)
        runs.remove(run.id)
    }

    suspend fun rerun() {
        val run = chooseRun() ?: return
        val target = checkNotNull(run.build.target)
        val grant = requests.review(target.workspace, "run", target.graphFingerprint,
            "Rerun ${run.build.identity} on ${run.destinationId} as ${run.role}?") ?: return
        run("Rerun ${target.target}", Confirmed(run, grant), SargaWorkflowServer::rerun)
    }

    suspend fun inspect(capture: Boolean) {
        val run = chooseRun() ?: return
        val target = checkNotNull(run.build.target)
        val world = requests.text("Runtime World", "World name, if required", "") ?: return
        val topic = requests.choose("Runtime Inspection", listOf("camera", "mesh", "material", "lighting", "animation", "effects", "ui", "gameplay")) { it }
            ?: return
        val query = InspectionQuery(run, world.ifBlank { null }, null, setOf(topic), null)
        if (!capture) {
            val view = requests.query<RuntimeObservation>(query, SargaWorkflowServer::inspect)
            views.show("Inspect ${run.role}", "${view.mode} · observation ${view.sequence}\n${wireJson.toJson(view.values)}")
        } else {
            val kind = requests.choose("Sarga Runtime Capture", listOf("screenshot", "recording", "frame", "profile")) { it }
                ?: return
            val grant = requests.review(target.workspace, "inspection.capture", target.graphFingerprint,
                "Capture $kind for $topic from ${run.role} on ${run.destinationId}?") ?: return
            val output = requests.run<RuntimeCapture>("Capture Sarga $kind", CaptureRequest(query, kind, null, grant),
                send = SargaWorkflowServer::capture)
            views.show("Runtime capture", IntellijEvidenceViews.describe(output.artefact, output.settings))
        }
    }

    private suspend fun launchSaved(target: TargetRef, entry: String?) {
        val page = requests.query<Page<ArtefactView>>(ArtefactQuery(target, null, null, null), SargaWorkflowServer::artefacts)
        val ref = requests.choose("Exact Saved Build", page.items.map { it.ref }) { "${it.format} · ${it.identity} · ${it.uri}" } ?: return
        val destination = destination(target) ?: return
        val selection = launch(target, destination, false, ref, entry) ?: return
        run("Run saved ${target.target}", selection, SargaWorkflowServer::runExisting)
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
            if (runs.put(role.id, role) != role) {
                console.print("${role.role} on ${role.destinationId} · process ${role.processId}\n", ConsoleViewContentType.SYSTEM_OUTPUT)
            }
        }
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

    private suspend fun chooseRun(): RunRef? =
        requests.choose("Sarga Runtime Role", runs.values.sortedBy { it.role }) {
            "${it.role} · ${it.destinationId} · ${it.processId}"
        }

    private suspend fun destination(target: TargetRef, id: String = ""): RunDestination? {
        val options = requests.query<List<RunDestination>>(target, SargaWorkflowServer::destinations)
        if (id.isNotBlank()) return checkNotNull(options.firstOrNull { it.id == id }) {
            "The configured Sarga run destination is unavailable."
        }
        return requests.choose("Sarga Run Destination", options) { "${it.id} · ${it.platform} · ${it.architecture}" }
    }

    private suspend fun buildRequest(target: TargetRef, destination: RunDestination?, configuredAction: String? = null): BuildRequest? {
        val action = configuredAction?.ifBlank { "compile" }
            ?: requests.text("Sarga Build Action", "SDK compile or a declared Gradle task path", "compile") ?: return null
        require(action == "compile" || action.startsWith(":")) { "Enter compile or a declared Gradle task path." }
        val platform = if (action == "compile") "jvm" else destination?.platform ?: "jvm"
        val architecture = if (action == "compile") "any" else destination?.architecture ?: "any"
        val grant = requests.review(target.workspace, action, target.graphFingerprint,
            "Build ${target.module} · ${target.target} with $action for $platform · $architecture?") ?: return null
        return BuildRequest(target, target.target, "client", platform, architecture, null, action, grant)
    }

    private suspend fun launch(
        target: TargetRef, destination: RunDestination, debug: Boolean,
        ref: ArtefactRef? = null, entry: String? = null, selectedRole: String? = null,
    ): LaunchRequest? {
        val role = selectedRole?.ifBlank { "client" }
            ?: requests.text("Runtime Role", "Role to launch", "client")?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val selection = listOfNotNull(target.target, destination.id, role, ref?.identity, entry).joinToString("\n")
        val grant = requests.review(target.workspace, "run", target.graphFingerprint, "Run this Sarga selection?\n$selection") ?: return null
        return LaunchRequest(target, ref, destination.id, target.target, entry, null, emptyList(), listOf(role), debug, grant)
    }
}

internal data class DebugLaunch(val request: BuildRunRequest, val role: String)
