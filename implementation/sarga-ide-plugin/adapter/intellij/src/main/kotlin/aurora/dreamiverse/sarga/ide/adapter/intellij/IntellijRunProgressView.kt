package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunState
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.GraphicsEnvironment
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Duration
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JProgressBar

private fun resultIdentity(ref: ArtefactRef) = Triple(ref.receiptId, ref.identity, ref.uri)

private fun isLog(ref: ArtefactRef): Boolean = ref.format == "log" || ref.format == "sarga-unreal-log"

private fun runResultButton(
    ref: ArtefactRef,
    primary: Boolean,
    producer: String,
    open: () -> Unit,
): JButton {
    val tag = if (primary) "Primary · " else ""
    val rawPath = ref.uri.path.orEmpty()
    val path = rawPath.trimEnd('/')
    val file = path.substringAfterLast('/').ifBlank { ref.format }
    val parts = listOfNotNull(file, ref.format, ref.receiptId, producer)
    val label = parts.filter(String::isNotBlank).joinToString(" · ")
    return JButton("$tag$label").apply {
        toolTipText = ref.uri.toString()
        addActionListener { open() }
    }
}

private fun runProgressDetails(
    diagnostics: Collection<Diagnostic>,
    status: List<String>,
    showDiagnostics: Boolean,
    showLogReferences: Boolean,
    logUris: List<String>,
): String =
    buildList {
        for (issue in diagnostics) {
            if (showDiagnostics) add(issue.description())
            if (showLogReferences) {
                addAll(issue.logReferences)
                issue.log?.uri?.let { add(it.toString()) }
            }
        }
        addAll(status)
        addAll(logUris)
    }.distinct().joinToString("\n")

private fun runResultLabels(
    run: Boolean,
    empty: Boolean,
    invocation: String?,
): List<String> =
    if (run) {
        listOfNotNull(
            "Artefacts from this run",
            invocation?.let { "Invocation · $it" },
            "No artefacts for this run.".takeIf { empty },
        )
    } else {
        listOfNotNull("Build Results".takeUnless { empty })
    }

private const val MAX_STATUS_LINES = 100

/** Displays only stages and evidence reported by the selected operation. */
internal class IntellijRunProgressView(
    private val project: Project,
    private val interactiveLogs: Boolean = false,
) : JPanel(BorderLayout()) {
    private val requests get() = project.service<IntellijRequests>()
    private val graph = JPanel(FlowLayout(FlowLayout.LEADING))
    private val details = JBTextArea().apply { isEditable = false }
    private val results = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val actions = JPanel(FlowLayout(FlowLayout.LEADING))
    private val stages = linkedMapOf<String, Stage>()
    private var active: String? = null
    private var selected: ArtefactRef? = null
    private var sequence = -1L
    private var operation: String? = null
    private var invocation: String? = null
    private var completed = false
    private var outputs = emptyList<ArtefactRef>()
    private var primary: ArtefactRef? = null
    private var generation = 0
    private var pipeline: RunGraphLayout? = null
    var stageMenu: ((String) -> JPopupMenu?)? = null
    private var viewingLogs = false
    private var observingShared = false

    init {
        isVisible = false
        add(
            JPanel(BorderLayout()).apply {
                add(JBLabel("Progress"), BorderLayout.NORTH)
                add(JBScrollPane(graph), BorderLayout.CENTER)
            },
            BorderLayout.NORTH,
        )
        add(
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                if (interactiveLogs) {
                    add(
                        JPanel(FlowLayout(FlowLayout.LEADING)).apply {
                            add(
                                JButton("Details").apply {
                                    addActionListener {
                                        viewingLogs = false
                                        render()
                                    }
                                },
                            )
                            add(
                                JButton("Logs").apply {
                                    addActionListener {
                                        viewingLogs = true
                                        render()
                                    }
                                },
                            )
                            add(
                                JButton("Run Results").apply {
                                    addActionListener {
                                        viewingLogs = false
                                        active = null
                                        selected = null
                                        actions.removeAll()
                                        render()
                                    }
                                },
                            )
                        },
                    )
                }
                add(details)
                add(results)
                add(actions)
            },
            BorderLayout.CENTER,
        )
    }

    /** Starts a new editor invocation and returns its scoped progress subscription. */
    fun begin(observesPipeline: Boolean = false): (SargaProgress) -> Unit {
        val current = ++generation
        stages.clear()
        active = null
        selected = null
        actions.removeAll()
        outputs = emptyList()
        primary = null
        sequence = -1
        operation = null
        invocation = null
        completed = false
        pipeline = null
        viewingLogs = false
        observingShared = false
        render()
        return { event ->
            ApplicationManager.getApplication().invokeLater {
                if (current == generation && !project.isDisposed) report(event, observesPipeline)
            }
        }
    }

    fun complete(result: BuildOutput?) {
        if (result != null) completeOutputs(result.produced, result.primary)
    }

    fun completeOutputs(
        reported: List<ArtefactRef>,
        main: ArtefactRef? = null,
        runId: String? = null,
    ) {
        completed = true
        invocation = runId ?: invocation
        outputs = reported.distinctBy(::resultIdentity)
        primary = main
        for (ref in outputs) {
            val stage = ref.buildEvidence?.stageId ?: stages.keys.singleOrNull()
            stages[stage]?.receipts?.set(resultIdentity(ref), ref)
        }
        render()
    }

    fun close() {
        generation++
    }

    private fun report(
        event: SargaProgress,
        observesPipeline: Boolean,
    ) {
        val number = event.sequence ?: sequence + 1
        if (number <= sequence || (operation != null && operation != event.operationId)) return
        sequence = number
        operation = event.operationId ?: operation
        val stage = stages.getOrPut(event.stage) { Stage() }
        stage.phase = event.phase
        stage.percent = event.progress ?: stage.percent
        stage.elapsed = event.elapsed ?: stage.elapsed
        event.outputs.forEach { stage.receipts[resultIdentity(it)] = it }
        stage.diagnostics += event.diagnostics
        event.detail?.let(stage::recordStatus)
        event.diagnostics.mapNotNull(Diagnostic::log).forEach { stage.receipts[resultIdentity(it)] = it }
        if (observesPipeline) event.snapshot?.let { showPipeline(decode<PipelineRun>(it)) }
        render()
    }

    private fun showPipeline(snapshot: PipelineRun) {
        val current = pipeline
        val next = snapshot.graph
        if (current != null && next != null && current.revision != next.revision) return
        pipeline = next?.layout() ?: current
        val identity = snapshot.launch?.observation?.runId
        invocation = identity?.toString() ?: invocation
        pipeline?.labels.orEmpty().keys.forEach { id ->
            val stage = stages.getOrPut(id) { Stage() }
            stage.phase = snapshot.states[id] ?: stage.phase ?: OperationPhase.QUEUED
            snapshot.stageReceipts[id].orEmpty().forEach { stage.receipts[resultIdentity(it)] = it }
        }
        outputs = (snapshot.stageReceipts.values.flatten() + snapshot.evidence).distinctBy(::resultIdentity)
    }

    fun showShared(snapshot: SharedRunGraph) {
        observingShared = true
        invocation = snapshot.runId.toString()
        val known = snapshot.stages.map { it.declaration.id }.toSet()
        stages.keys.retainAll(known)
        active = active?.takeIf(known::contains)
        pipeline =
            RunGraphLayout(
                snapshot.runId.toString(),
                snapshot.stages.associate { it.declaration.id to it.declaration.label },
                snapshot.stages.associate { it.declaration.id to it.declaration.dependencies },
            )
        snapshot.stages.forEach { entry ->
            val state = entry.update?.state ?: SharedRunState.WAITING
            val stage = stages.getOrPut(entry.declaration.id) { Stage() }
            stage.reportedState = state.name
            stage.phase = state.phase()
            stage.status.clear()
            entry.update?.detail?.let(stage::recordStatus)
            entry.update?.let { stage.elapsed = Duration.ofMillis(it.elapsedMillis) }
            val counts = entry.update?.progress
            val completed = counts?.completed
            val total = counts?.total
            stage.percent = percent(completed, total)
            if (completed !=
                null
            ) {
                stage.recordStatus(
                    listOfNotNull(completed, total?.let { "of $it" }, counts?.unit).joinToString(" "),
                )
            }
        }
        render()
    }

    private fun renderGraph() {
        graph.removeAll()
        val declared = pipeline
        if (declared == null) {
            graph.layout = FlowLayout(FlowLayout.LEADING)
            stages.forEach { (id, stage) -> graph.add(node(id, stage)) }
            return
        }
        graph.layout = GridBagLayout()
        val levels = pipelineColumns(declared)
        val rows = mutableMapOf<Int, Int>()
        val ordered = (declared.labels.keys + stages.keys).distinct()
        ordered.forEach { id ->
            val stage = stages[id] ?: return@forEach
            val level = levels[id] ?: (levels.values.maxOrNull() ?: 0) + 1
            val row = rows.getOrDefault(level, 0)
            rows[level] = row + 1
            val cell =
                GridBagConstraints().apply {
                    gridx = level
                    gridy = row
                    anchor = GridBagConstraints.NORTHWEST
                    fill = GridBagConstraints.HORIZONTAL
                    insets = JBUI.insets(3)
                }
            graph.add(node(id, stage), cell)
        }
    }

    private fun render() {
        isVisible = stages.isNotEmpty() || outputs.isNotEmpty() || completed
        renderGraph()
        val highlighted = active?.let(stages::get)
        val stage = highlighted ?: stages.values.lastOrNull()
        details.text =
            runProgressDetails(
                stage?.diagnostics.orEmpty(),
                stage?.status.orEmpty(),
                showDiagnostics = !viewingLogs,
                showLogReferences = !interactiveLogs || viewingLogs,
                logUris = reportedOutputs.filter { viewingLogs && isLog(it) }.map { it.uri.toString() },
            )
        details.isVisible = details.text.isNotBlank()
        results.removeAll()
        results.isVisible = !viewingLogs
        actions.isVisible = !viewingLogs
        if (!viewingLogs) {
            val receipts = reportedOutputs.filterNot(::isLog)
            val labels = runResultLabels(interactiveLogs, receipts.isEmpty(), invocation ?: operation)
            labels.forEach { results.add(JBLabel(it)) }
            for (ref in receipts) {
                val origins = stages.filterValues { resultIdentity(ref) in it.receipts }.keys
                val producer = ref.buildEvidence?.stageId ?: origins.joinToString(", ")
                val button = runResultButton(ref, ref == primary, producer) { choose(ref) }
                button.addMouseListener(
                    object : MouseAdapter() {
                        override fun mousePressed(event: MouseEvent) = showMenu(event)

                        override fun mouseReleased(event: MouseEvent) = showMenu(event)

                        private fun showMenu(event: MouseEvent) {
                            if (event.isPopupTrigger) showArtefactContextMenu(project, button, event, ref)
                        }
                    },
                )
                results.add(button)
            }
        }
        revalidate()
        repaint()
    }

    private val reportedOutputs: List<ArtefactRef>
        get() {
            val scoped = active?.let(stages::get)?.receipts
            val seen = outputs + stages.values.flatMap { it.receipts.values }
            return scoped?.values?.toList() ?: seen.distinctBy(::resultIdentity)
        }

    private fun node(
        id: String,
        stage: Stage,
    ) = JPanel(BorderLayout()).apply {
        val state =
            (stage.reportedState ?: stage.phase?.name)
                ?.lowercase()
                ?.replaceFirstChar(Char::uppercase)
                .orEmpty()
        val label = pipeline?.labels?.get(id) ?: id.substringAfterLast('/')
        val parents = pipeline?.dependencies?.get(id).orEmpty()
        add(
            JButton("$label · $state").apply {
                toolTipText =
                    listOfNotNull(
                        "$id · $state",
                        parents.takeIf { it.isNotEmpty() }?.joinToString(", "),
                    ).joinToString(" · ")
                isSelected = active == id
                componentPopupMenu = if (observingShared) null else stageMenu?.invoke(id)
                addActionListener {
                    active = id
                    selected = null
                    actions.removeAll()
                    render()
                }
            },
            BorderLayout.NORTH,
        )
        if (parents.isNotEmpty()) add(JBLabel("← ${parents.joinToString(", ")}"), BorderLayout.CENTER)
        val animating = UISettings.getInstance().animateWindows && !GraphicsEnvironment.isHeadless()
        if ((animating && stage.phase == OperationPhase.RUNNING) || stage.percent != null) {
            add(
                JProgressBar().apply {
                    isIndeterminate = stage.percent == null
                    value = stage.percent ?: minimum
                    isStringPainted = stage.percent != null
                    border = JBUI.Borders.emptyTop(2)
                },
                BorderLayout.SOUTH,
            )
        }
    }

    private fun choose(ref: ArtefactRef) {
        selected = ref
        val owner = generation
        actions.removeAll()
        actions.add(JBLabel("${ref.uri} · ${ref.receiptId ?: ref.identity}"))
        val workspace = ref.target?.workspace ?: return
        val subject = IntellijActionSubject(evidence = IntellijEvidenceSelection(result = ref))
        val anchor = IntellijActionAnchor(null, null, workspace, sidebarSubject = subject)
        val exact: (IntellijActionCandidate) -> Boolean = { candidate ->
            val saved = candidate.evidence?.ref
            saved != null && saved.receiptId == ref.receiptId && saved.identity == ref.identity &&
                saved.uri == ref.uri && candidate.diagnostic == null
        }
        requests.action {
            val context = requests.actionContext(IntellijActionSelection(subject, workspace))
            val admitted =
                context.actions.filter {
                    it.id in resultActions && it.diagnostic == null &&
                        it.candidates.any(exact)
                }
            withContext(Dispatchers.EDT) {
                if (selected == ref && owner == generation) {
                    admitted.forEach { offer ->
                        actions.add(
                            JButton(resultActions.getValue(offer.id)).apply {
                                addActionListener {
                                    requests.action {
                                        project.service<IntellijMenuContext>().invoke(
                                            anchor,
                                            offer.id,
                                            exact,
                                        )
                                    }
                                }
                            },
                        )
                    }
                    revalidate()
                    repaint()
                }
            }
        }
    }

    private data class Stage(
        var phase: OperationPhase? = null,
        var percent: Int? = null,
        var elapsed: Duration? = null,
        var reportedState: String? = null,
        val receipts: MutableMap<Triple<String?, String, java.net.URI>, ArtefactRef> = linkedMapOf(),
        val diagnostics: MutableSet<Diagnostic> = linkedSetOf(),
        val status: ArrayDeque<String> = ArrayDeque(),
    ) {
        fun recordStatus(line: String) {
            if (status.size == MAX_STATUS_LINES) status.removeFirst()
            status.addLast(line)
        }
    }

    private companion object {
        val resultActions =
            mapOf(
                "results.open" to "Open Result",
                "results.preview" to "Preview",
                "results.open-blender" to "Open in Blender",
                "results.open-unreal" to "Open in Unreal Editor",
                "asset.import" to "Import",
                "asset.reimport" to "Reimport",
                "run.saved-build" to "Run Saved Build",
                "results.delivery" to "Review Delivery",
            )
    }
}

private fun pipelineColumns(graph: RunGraphLayout): Map<String, Int> {
    val columns = mutableMapOf<String, Int>()
    val pending = graph.labels.keys.toMutableSet()
    while (pending.isNotEmpty()) {
        val ready = pending.filter { id -> graph.dependencies[id].orEmpty().none(pending::contains) }
        if (ready.isEmpty()) break
        for (id in ready) {
            val upstream =
                graph.dependencies[id]
                    .orEmpty()
                    .mapNotNull(columns::get)
                    .maxOrNull()
            columns[id] = upstream?.inc() ?: 0
            pending.remove(id)
        }
    }
    return columns
}

private data class RunGraphLayout(
    val revision: String,
    val labels: Map<String, String>,
    val dependencies: Map<String, List<String>>,
)

private fun PipelineGraph.layout() = RunGraphLayout(revision, nodes.associate { it.id to it.label }, dependencies)

private fun SharedRunState.phase(): OperationPhase =
    when (this) {
        SharedRunState.WAITING -> OperationPhase.QUEUED
        SharedRunState.RUNNING -> OperationPhase.RUNNING
        SharedRunState.REUSED -> OperationPhase.REUSED
        SharedRunState.SUCCEEDED -> OperationPhase.COMPLETED
        SharedRunState.FAILED -> OperationPhase.FAILED
        SharedRunState.BLOCKED -> OperationPhase.SKIPPED
        SharedRunState.CANCELLED -> OperationPhase.CANCELLED
    }

private const val FULL_PROGRESS_PERCENT = 100

private fun percent(
    completed: Long?,
    total: Long?,
): Int? =
    if (completed != null && total != null && total > 0) {
        ((completed.toDouble() / total) * FULL_PROGRESS_PERCENT).toInt().coerceIn(0, FULL_PROGRESS_PERCENT)
    } else {
        null
    }
