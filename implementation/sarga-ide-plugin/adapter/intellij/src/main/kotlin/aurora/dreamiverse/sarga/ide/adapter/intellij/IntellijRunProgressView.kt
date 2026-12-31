package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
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
import java.time.Duration
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JProgressBar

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
    private var outputs = emptyList<ArtefactRef>()
    private var primary: ArtefactRef? = null
    private var generation = 0
    private var pipeline: PipelineGraph? = null
    var stageMenu: ((String) -> JPopupMenu?)? = null
    private var viewingLogs = false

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
        pipeline = null
        viewingLogs = false
        render()
        return { event ->
            ApplicationManager.getApplication().invokeLater {
                if (current == generation && !project.isDisposed) report(event, observesPipeline)
            }
        }
    }

    fun complete(result: BuildOutput?) = completeOutputs(result?.produced.orEmpty(), result?.primary)

    fun completeOutputs(
        reported: List<ArtefactRef>,
        main: ArtefactRef? = null,
    ) {
        outputs = reported.distinctBy { it.identity to it.uri }
        primary = main
        for (ref in outputs) {
            val stage = ref.buildEvidence?.stageId ?: stages.keys.singleOrNull()
            stages[stage]?.receipts?.set(ref.identity to ref.uri, ref)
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
        event.outputs.forEach { stage.receipts[it.identity to it.uri] = it }
        stage.diagnostics += event.diagnostics
        event.detail?.let(stage::recordStatus)
        event.diagnostics.mapNotNull(Diagnostic::log).forEach { stage.receipts[it.identity to it.uri] = it }
        if (observesPipeline) event.snapshot?.let { showPipeline(decode<PipelineRun>(it)) }
        render()
    }

    private fun showPipeline(snapshot: PipelineRun) {
        val current = pipeline
        val next = snapshot.graph
        if (current != null && next != null && current.revision != next.revision) return
        pipeline = next ?: current
        pipeline?.nodes.orEmpty().forEach { node ->
            val stage = stages.getOrPut(node.id) { Stage() }
            stage.phase = snapshot.states[node.id] ?: stage.phase ?: OperationPhase.QUEUED
            snapshot.stageReceipts[node.id].orEmpty().forEach { stage.receipts[it.identity to it.uri] = it }
        }
        outputs = (snapshot.stageReceipts.values.flatten() + snapshot.evidence).distinctBy { it.identity to it.uri }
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
        val ordered = (declared.nodes.map { it.id } + stages.keys).distinct()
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
        isVisible = stages.isNotEmpty() || outputs.isNotEmpty()
        renderGraph()
        val highlighted = active?.let(stages::get)
        val stage = highlighted ?: stages.values.lastOrNull()
        details.text =
            buildList {
                stage?.diagnostics.orEmpty().forEach { issue ->
                    if (!viewingLogs) add(issue.description())
                    if (!interactiveLogs || viewingLogs) {
                        addAll(issue.logReferences)
                        issue.log?.uri?.let { add(it.toString()) }
                    }
                }
                addAll(stage?.status.orEmpty())
            }.joinToString("\n")
        details.isVisible = details.text.isNotBlank()
        results.removeAll()
        val receipts = highlighted?.receipts?.values?.toList() ?: outputs
        if (receipts.isNotEmpty()) results.add(JBLabel("Run Results"))
        receipts.forEach { ref ->
            val tag = if (ref == primary) "Primary · " else ""
            results.add(
                JButton("$tag${ref.format} · ${ref.receiptId ?: ref.identity}").apply {
                    toolTipText = ref.uri.toString()
                    addActionListener { choose(ref) }
                },
            )
        }
        revalidate()
        repaint()
    }

    private fun node(
        id: String,
        stage: Stage,
    ) = JPanel(BorderLayout()).apply {
        val state =
            stage.phase
                ?.name
                ?.lowercase()
                ?.replaceFirstChar(Char::uppercase)
                .orEmpty()
        val label = pipeline?.nodes?.firstOrNull { it.id == id }?.label ?: id.substringAfterLast('/')
        val parents = pipeline?.dependencies?.get(id).orEmpty()
        add(
            JButton("$label · $state").apply {
                toolTipText =
                    listOfNotNull(
                        "$id · $state",
                        parents.takeIf { it.isNotEmpty() }?.joinToString(", "),
                    ).joinToString(" · ")
                isSelected = active == id
                componentPopupMenu = stageMenu?.invoke(id)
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
        actions.removeAll()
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
                if (selected == ref) {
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
        val receipts: MutableMap<Pair<String, java.net.URI>, ArtefactRef> = linkedMapOf(),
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
                "run.saved-build" to "Run Saved Build",
                "results.delivery" to "Review Delivery",
            )
    }
}

private fun pipelineColumns(graph: PipelineGraph): Map<String, Int> {
    val columns = mutableMapOf<String, Int>()
    val pending = graph.nodes.map { it.id }.toMutableSet()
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
