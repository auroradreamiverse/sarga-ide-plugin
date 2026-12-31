package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import com.intellij.openapi.application.EDT
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal data class IntellijDebugEvidenceActions(
    val read: suspend (RunRef, ArtefactRef?) -> RuntimeObservation,
    val capture: suspend (RunRef, RuntimeObservation, RuntimeCaptureOption) -> RuntimeCapture?,
    val open: suspend (ArtefactRef) -> Unit,
)

internal class IntellijDebugEvidence(
    private val requests: IntellijRequests,
    private val actions: IntellijDebugEvidenceActions,
) : JPanel() {
    private var current: IntellijDebuggerUpdate? = null
    private var observation: RuntimeObservation? = null
    private var visible = false
    private var work: Job? = null
    private var owner = 0L
    private val receipts = mutableListOf<RuntimeCapture>()
    private val text = JBTextArea(6, 40).apply { isEditable = false }
    private val scroll = JBScrollPane(text).apply { isVisible = false }
    private val message = JBLabel()
    private val menu = JPanel()
    private val results = JPanel()
    private val gameplay = JButton("Gameplay")

    init {
        isVisible = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        add(gameplay)
        add(message)
        add(scroll)
        add(menu)
        add(results)
        gameplay.addActionListener {
            visible = true
            read()
        }
    }

    /** Updates only on an actual debugger state transition. Log records leave the checkpoint intact. */
    fun accept(update: IntellijDebuggerUpdate) {
        if (update.state == null) return
        val changed = current?.run != update.run
        val sameState = current?.state == update.state
        if (changed) {
            close()
            observation = null
            receipts.clear()
            message.text = ""
        }
        current = update
        isVisible = true
        val changedLiveState = !update.finished && (changed || !sameState)
        if (visible && work == null && changedLiveState) read()
        render()
    }

    fun close() {
        owner++
        work?.cancel()
        work = null
    }

    private fun read(receipt: ArtefactRef? = null) {
        val scope = current ?: return
        if (scope.finished && receipt == null) return
        execute(scope) { run ->
            val selected = actions.read(run, receipt)
            withContext(Dispatchers.EDT) {
                if (current?.run == run) observation = selected
            }
        }
    }

    private fun execute(
        scope: IntellijDebuggerUpdate,
        workItem: suspend (RunRef) -> Unit,
    ) {
        work?.cancel()
        val attempt = ++owner
        message.text = ""
        work =
            requests.launchOperation {
                try {
                    workItem(scope.run)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (problem: IllegalStateException) {
                    withContext(Dispatchers.EDT) {
                        if (attempt == owner) message.text = problem.message.orEmpty()
                    }
                } catch (problem: ResponseErrorException) {
                    withContext(Dispatchers.EDT) {
                        if (attempt == owner) message.text = problem.message.orEmpty()
                    }
                } finally {
                    withContext(Dispatchers.EDT) {
                        if (attempt == owner) {
                            work = null
                            render()
                        }
                    }
                }
            }
        render()
    }

    private fun render() {
        val scope = current ?: return
        val report = observation
        val recorded = report?.mode == "recorded" || report?.availability == "retained"
        gameplay.isEnabled = !scope.finished && work == null
        menu.removeAll()
        results.removeAll()
        scroll.isVisible = visible && report != null
        if (report != null) {
            val state =
                when {
                    recorded -> "Recorded"
                    scope.finished -> "Last observed"
                    else -> scope.state
                }
            text.text = gameplayText(report, state)
            if (!scope.finished && !recorded) {
                for (option in report.captureOptions.orEmpty()) menu.add(captureButton(scope, report, option))
            }
        }
        receipts.forEach { results.add(receiptButton(it)) }
        revalidate()
        repaint()
    }

    private fun receiptButton(capture: RuntimeCapture): JButton {
        val label = if (capture.kind == "trace") "View Recorded Evidence" else "Open ${capture.artefact.format}"
        return JButton(label).apply {
            addActionListener {
                if (capture.kind == "trace") {
                    read(capture.artefact)
                } else {
                    requests.action { actions.open(capture.artefact) }
                }
            }
        }
    }

    private fun captureButton(
        scope: IntellijDebuggerUpdate,
        report: RuntimeObservation,
        option: RuntimeCaptureOption,
    ): JButton {
        val label = if (option.id == "unreal-frame") "Capture Frame" else option.id
        return JButton(label).apply {
            isEnabled = work == null && option.state == "supported" && option.prerequisites.isEmpty()
            toolTipText = option.prerequisites.joinToString("\n") { it.message }
            addActionListener {
                execute(scope) { run ->
                    actions.capture(run, report, option)?.let { captured ->
                        withContext(Dispatchers.EDT) { if (current?.run == run) receipts.add(captured) }
                    }
                }
            }
        }
    }
}

private fun gameplayText(
    report: RuntimeObservation,
    state: String?,
): String =
    buildString {
        appendLine(listOfNotNull(state, report.mode, report.run.role, report.world, report.profile).joinToString(" · "))
        if (report.gameRecords.isEmpty()) appendLine("Sarga reported no gameplay facts at this checkpoint.")
        report.gameRecords.forEach { record ->
            appendLine()
            appendLine(listOfNotNull(record.topic, record.entity).joinToString(" · "))
            record.values.forEach { (name, value) -> appendLine("$name · $value") }
        }
    }
