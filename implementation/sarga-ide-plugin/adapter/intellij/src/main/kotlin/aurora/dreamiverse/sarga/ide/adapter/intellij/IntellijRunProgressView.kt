package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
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
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JProgressBar

private const val MAX_STATUS_LINES = 100

/** Displays only stages and evidence reported by the selected operation. */
internal class IntellijRunProgressView(
    private val project: Project,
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
                add(details)
                add(results)
                add(actions)
            },
            BorderLayout.CENTER,
        )
    }

    /** Starts a new editor invocation and returns its scoped progress subscription. */
    fun begin(): (SargaProgress) -> Unit {
        val current = ++generation
        stages.clear()
        active = null
        selected = null
        actions.removeAll()
        outputs = emptyList()
        primary = null
        sequence = -1
        operation = null
        render()
        return { event ->
            ApplicationManager.getApplication().invokeLater {
                if (current == generation && !project.isDisposed) report(event)
            }
        }
    }

    fun complete(result: BuildOutput?) {
        outputs = result?.produced.orEmpty()
        primary = result?.primary
        for (ref in outputs) {
            val stage = ref.buildEvidence?.stageId ?: stages.keys.singleOrNull()
            stages[stage]?.receipts?.set(ref.identity to ref.uri, ref)
        }
        render()
    }

    fun close() {
        generation++
    }

    private fun report(event: SargaProgress) {
        val number = event.sequence ?: sequence + 1
        if (number <= sequence || (operation != null && operation != event.operationId)) return
        sequence = number
        operation = event.operationId ?: operation
        val stage = stages.getOrPut(event.stage) { Stage() }
        stage.phase = event.phase
        stage.percent = event.progress ?: stage.percent
        event.outputs.forEach { stage.receipts[it.identity to it.uri] = it }
        stage.diagnostics += event.diagnostics
        event.detail?.let(stage::recordStatus)
        event.diagnostics.mapNotNull(Diagnostic::log).forEach { stage.receipts[it.identity to it.uri] = it }
        render()
    }

    private fun render() {
        isVisible = stages.isNotEmpty() || outputs.isNotEmpty()
        graph.removeAll()
        stages.entries.forEachIndexed { index, (id, stage) ->
            if (index > 0) graph.add(JBLabel("→"))
            graph.add(node(id, stage))
        }
        val highlighted = active?.let(stages::get)
        val stage = highlighted ?: stages.values.lastOrNull()
        details.text =
            buildList {
                stage?.diagnostics.orEmpty().forEach { issue ->
                    add(issue.description())
                    addAll(issue.logReferences)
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
        val label = id.substringAfterLast('/')
        add(
            JButton("$label · $state").apply {
                toolTipText = "$id · $state"
                isSelected = active == id
                addActionListener {
                    active = id
                    selected = null
                    actions.removeAll()
                    render()
                }
            },
            BorderLayout.NORTH,
        )
        if (stage.phase == OperationPhase.RUNNING || stage.percent != null) {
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
