package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal data class IntellijGameRunSelection(
    val label: String,
    val inputs: IntellijRunSelection.LaunchInputs,
    val saved: ArtefactRef?,
    val configured: String?,
    val debug: Boolean = false,
)

internal typealias GameDebugAction =
    suspend (RunDestination, BuildAction?, List<String>, (SargaProgress) -> Unit, IntellijDebuggerObserver) -> Unit

internal interface IntellijGameRunActions {
    val debugSaved: GameDebugAction? get() = null
    val debugNew: GameDebugAction? get() = null
    val attach: (suspend (RunRef, IntellijDebuggerObserver) -> Unit)? get() = null
    val detach: (suspend (RunRef) -> Unit)? get() = null
    val gameplay: IntellijDebugEvidenceActions? get() = null

    suspend fun destinations(): List<RunDestination>

    suspend fun builds(destination: RunDestination): List<BuildAction>

    suspend fun start(
        destination: RunDestination,
        build: BuildAction?,
        arguments: List<String>,
        observe: (SargaProgress) -> Unit,
    ): RunSession?

    suspend fun cancel(operation: String)

    suspend fun stop(run: RunRef)

    suspend fun rerun(
        run: RunRef,
        observe: (SargaProgress) -> Unit,
    ): RunSession?
}

internal suspend fun openGameRunView(
    project: Project,
    selection: IntellijGameRunSelection,
    actions: IntellijGameRunActions,
) {
    val destinations = actions.destinations()
    val destination = pickDestination(selection, destinations)
    val builds = destination?.let { actions.builds(it) }.orEmpty()
    withContext(Dispatchers.EDT) {
        val view =
            IntellijGameRunView(
                project.service<IntellijRequests>(),
                selection,
                actions,
                InitialGameRunChoices(destinations, destination, builds),
                IntellijRunProgressView(project, interactiveLogs = true),
            )
        val file = SargaEditorFile("Sarga Run", JBScrollPane(view), view)
        val editor = FileEditorManager.getInstance(project)
        val tabs = project.service<IntellijRunDebugViews>().resultTabs
        val showResults: (RunRef) -> Boolean = { role ->
            if (role in view.resultRoles) {
                editor.openFile(file, true)
                view.resultsButton.doClick(0)
                true
            } else {
                false
            }
        }
        tabs.add(showResults)
        Disposer.register(view) { tabs.remove(showResults) }
        editor.openFile(file, true)
    }
}

private data class InitialGameRunChoices(
    val destinations: List<RunDestination>,
    val selected: RunDestination?,
    val builds: List<BuildAction>,
)

private fun pickDestination(
    selection: IntellijGameRunSelection,
    destinations: List<RunDestination>,
): RunDestination? {
    val preferred = selection.configured ?: "desktop-packaged"
    return destinations.singleOrNull {
        it.id == preferred &&
            it.prerequisites.none { issue -> issue.severity == "error" }
    }
}

private class IntellijGameRunView(
    private val requests: IntellijRequests,
    private val selection: IntellijGameRunSelection,
    private val actions: IntellijGameRunActions,
    initial: InitialGameRunChoices,
    private val progress: IntellijRunProgressView,
) : JPanel(BorderLayout()),
    Disposable {
    private var destinations = initial.destinations
    private var destination = initial.selected
    private var builds = initial.builds
    private var build = builds.singleOrNull()
    private var operation: String? = null
    private var sequence = -1L
    private var session: RunSession? = null
    val resultRoles: List<RunRef> get() = session?.roles.orEmpty()
    val resultsButton: JButton get() = progress.resultsButton
    private var job: Job? = null
    private var running = false
    private var message = destinationProblem(selection.configured, destination, destinations)
    private val runButton =
        JButton(
            when {
                selection.debug -> "Debug Game"
                selection.saved != null -> "Run Saved Build"
                else -> "Run Game"
            },
        )
    private val debugSaved = JButton("Debug")
    private val header = JPanel(FlowLayout(FlowLayout.LEADING))
    private val fields = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val arguments = JBTextArea(3, 36)
    private val status = JBTextArea().apply { isEditable = false }
    private val controls = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val debugger =
        IntellijRunDebugger(requests, actions::stop, actions.detach, actions.gameplay) {
            runButton.isEnabled = canRun()
            debugSaved.isEnabled = canRun()
        }

    init {
        add(header, BorderLayout.NORTH)
        add(
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(fields)
                add(status)
                add(progress)
                add(debugger)
                add(controls)
            },
            BorderLayout.CENTER,
        )
        runButton.addActionListener { start(actions.debugNew) }
        debugSaved.addActionListener { start(actions.debugSaved) }
        render()
    }

    private fun start(debug: GameDebugAction?) {
        val current = destination ?: return
        if (!canRun()) return
        val selected = build
        val inputs =
            arguments.text
                .lineSequence()
                .filter(String::isNotBlank)
                .toList()
                .takeIf { current.acceptsArguments }
                .orEmpty()
        val report = debugger.observe()
        execute { observe ->
            recheck(current, selected)
            if (debug == null) {
                actions.start(current, selected, inputs, observe)
            } else {
                debug(current, selected, inputs, { observe(it.copy(snapshot = null)) }, report)
                null
            }
        }
    }

    override fun dispose() {
        job?.cancel()
        debugger.close()
        progress.close()
    }

    private fun configure(selected: RunDestination) {
        message = ""
        destination = selected
        builds = emptyList()
        build = null
        begin {
            val choices =
                if (selected.prerequisites.any { it.severity == "error" }) {
                    emptyList()
                } else {
                    actions.builds(
                        selected,
                    )
                }
            withContext(Dispatchers.EDT) {
                builds = choices
                build = choices.singleOrNull()
            }
        }
    }

    private suspend fun recheck(
        current: RunDestination,
        selected: BuildAction?,
    ) {
        val offered = actions.destinations()
        if (current !in offered) {
            withContext(Dispatchers.EDT) {
                destinations = offered
                destination = null
                builds = emptyList()
                build = null
            }
            error("The selected SDK destination changed. Review the current options.")
        }
        if (selected != null) {
            val available = actions.builds(current)
            if (selected !in available) {
                withContext(Dispatchers.EDT) {
                    builds = available
                    build = null
                }
                error("The destination build changed. Review the current SDK action.")
            }
        }
    }

    private fun begin(work: suspend () -> Unit) {
        if (running) return
        running = true
        render()
        job =
            requests.launchOperation {
                try {
                    work()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: IllegalStateException) {
                    withContext(Dispatchers.EDT) { message = failure.message.orEmpty() }
                } catch (failure: ResponseErrorException) {
                    withContext(Dispatchers.EDT) { message = failure.message.orEmpty() }
                } finally {
                    withContext(Dispatchers.EDT) {
                        running = false
                        operation = null
                        render()
                    }
                }
            }
    }

    private fun execute(work: suspend ((SargaProgress) -> Unit) -> RunSession?) {
        if (running) return
        sequence = -1
        session = null
        message = ""
        val report = progress.begin()
        begin {
            val result =
                work { event ->
                    report(event)
                    ApplicationManager.getApplication().invokeLater {
                        if (admitProgress(event)) {
                            event.snapshot?.let { session = decode<RunSession>(it) }
                            renderControls()
                        }
                    }
                }
            if (result != null) {
                withContext(Dispatchers.EDT) {
                    session = result
                    progress.completeOutputs(result.outputs + result.logs, runId = result.id)
                }
            }
        }
    }

    private fun admitProgress(event: SargaProgress): Boolean {
        val id = event.operationId
        val order = event.sequence
        val current = operation == null || operation == id
        val attached = running && id != null && current
        return if (attached && order != null && order > sequence) {
            operation = id
            sequence = order
            true
        } else {
            false
        }
    }

    private fun canRun(): Boolean {
        val selected = destination ?: return false
        val available = selected.prerequisites.none { it.severity == "error" }
        val hasBuild = selection.saved != null || build?.prerequisites?.none { it.severity == "error" } == true
        val hasSession = session?.phase == OperationPhase.RUNNING
        val ready = available && hasBuild
        return !hasSession && !running && ready && !debugger.acceptingControls
    }

    private fun render() {
        runButton.isEnabled = canRun()
        header.removeAll()
        header.add(JBLabel(selection.label))
        header.add(runButton)
        if (actions.debugSaved != null) {
            debugSaved.isEnabled = canRun()
            header.add(debugSaved)
        }
        fields.removeAll()
        if (selection.debug && selection.saved == null) {
            fields.add(moduleField("Cache", JBLabel(WARM_BUILD_CACHE)))
            fields.add(JBLabel("The SDK cannot apply Cold to this debugger build."))
        }
        selection.inputs.entry?.let { fields.add(JBLabel("Entry · $it")) }
        fields.add(JBLabel("Role · ${selection.inputs.role}"))
        build?.native?.let {
            fields.add(
                JBLabel("Engine · ${it.engine} · ${it.engineBaseline} · ${it.toolchainRevision}"),
            )
        }
        selection.saved?.let {
            fields.add(JBLabel("Receipt · ${it.receiptId ?: it.identity}"))
            it.launch?.variant?.let { variant -> fields.add(JBLabel("Variant · $variant")) }
        }
        val ordered = destinations.sortedBy(RunDestination::kind)
        fields.add(
            moduleField(
                "Destination",
                gameOptionSelector(ordered, destination, ::destinationLabel, !running, ::configure),
            ),
        )
        if (selection.saved == null) {
            fields.add(
                moduleField(
                    "Build",
                    gameOptionSelector(builds, build, ::buildLabel, !running) {
                        build = it
                        render()
                    },
                ),
            )
        }
        if (destination?.acceptsArguments == true) {
            arguments.isEditable = !running
            fields.add(moduleField("Arguments (one per line)", JBScrollPane(arguments)))
        }
        status.text =
            (
                listOf(message) + destination?.prerequisites.orEmpty().map { it.message } +
                    build?.prerequisites.orEmpty().map { it.message }
            ).filter(String::isNotBlank).joinToString("\n")
        status.isVisible = status.text.isNotBlank()
        renderControls()
    }

    private fun renderControls() {
        controls.removeAll()
        val current = session
        val active = current?.phase == OperationPhase.RUNNING
        operation?.takeIf { running && !active }?.let { id ->
            controls.add(JButton("Cancel").apply { addActionListener { requests.action { actions.cancel(id) } } })
        }
        if (current != null) {
            current.installReceiptId?.let { controls.add(JBLabel("Install · $it")) }
            current.nativeState?.let { controls.add(JBLabel("Start · $it")) }
            current.readiness?.let { controls.add(JBLabel("Readiness · $it")) }
            current.roles.forEach { run ->
                val attach: (() -> Unit)? =
                    actions.attach?.takeIf { active }?.let { connect ->
                        {
                            val report = debugger.observe()
                            requests.action { connect(run, report) }
                        }
                    }
                val primary: () -> Unit = {
                    if (active) {
                        requests.action { stop(run) }
                    } else {
                        execute { actions.rerun(run, it) }
                    }
                }
                controls.add(gameRunRoleButton(run, active, primary, attach))
            }
            (current.logs.map { it.uri } + current.liveLogs).distinct().forEach { controls.add(JBLabel(it.toString())) }
        }
        revalidate()
        repaint()
    }

    private suspend fun stop(run: RunRef) {
        actions.stop(run)
        withContext(Dispatchers.EDT) {
            session =
                session?.let { current ->
                    val remaining = current.roles.filterNot { it.id == run.id && it.role == run.role }
                    if (remaining.isEmpty()) {
                        current.copy(
                            phase = OperationPhase.CANCELLED,
                        )
                    } else {
                        current.copy(roles = remaining)
                    }
                }
            render()
        }
    }
}

private fun gameRunRoleButton(
    run: RunRef,
    active: Boolean,
    primary: () -> Unit,
    attach: (() -> Unit)?,
): JPanel =
    JPanel(FlowLayout(FlowLayout.LEADING)).apply {
        add(JBLabel("${run.role} · ${run.destinationId}"))
        attach?.let { add(JButton("Attach Debugger").apply { addActionListener { it() } }) }
        add(JButton(if (active) "Stop" else "Rerun").apply { addActionListener { primary() } })
    }

private fun <T> gameOptionSelector(
    values: List<T>,
    selected: T?,
    label: (T) -> String,
    enabled: Boolean,
    set: (T) -> Unit,
): ComboBox<String> =
    ComboBox(values.map(label).toTypedArray()).apply {
        selectedIndex = values.indexOfFirst { it == selected }
        isEnabled = enabled
        addActionListener { values.getOrNull(selectedIndex)?.let(set) }
    }

private fun destinationLabel(value: RunDestination) =
    "${value.kind} · ${value.id} · ${value.platform} · ${value.architecture}"

private fun buildLabel(value: BuildAction) = "${value.variant} · ${value.id} · ${value.toolchain}"

private fun destinationProblem(
    configured: String?,
    selected: RunDestination?,
    offered: List<RunDestination>,
): String =
    when {
        configured != null && selected == null -> {
            val reason =
                offered
                    .singleOrNull { it.id == configured }
                    ?.prerequisites
                    .orEmpty()
                    .joinToString(
                        " ",
                    ) { it.message }
                    .ifBlank { "The SDK did not report it for the selected entry and role." }
            "$configured is unavailable. $reason Choose a destination."
        }

        offered.isEmpty() -> {
            "The SDK did not report a destination for the selected entry and role."
        }

        else -> {
            ""
        }
    }
