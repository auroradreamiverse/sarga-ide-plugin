package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal data class IntellijDebuggerUpdate(
    val run: RunRef,
    val state: String? = null,
    val detail: String? = null,
    val log: String? = null,
    val access: String? = null,
    val finished: Boolean = false,
)

internal typealias IntellijDebuggerObserver = (IntellijDebuggerUpdate) -> Unit

/** Mirrors a native debugger opened from this Run view and ignores events after another attempt takes over. */
internal class IntellijRunDebugger(
    private val requests: IntellijRequests,
    stop: (suspend (RunRef) -> Unit)?,
    detach: (suspend (RunRef) -> Unit)?,
    gameplay: IntellijDebugEvidenceActions? = null,
    private val changed: () -> Unit,
) : JPanel() {
    private val status = JBLabel()
    private val location = JBLabel()
    private val access = JBLabel()
    private val logs = JBTextArea(4, 36).apply { isEditable = false }
    private val runControls = JPanel(FlowLayout(FlowLayout.LEADING))
    private val evidence = gameplay?.let { IntellijDebugEvidence(requests, it) }
    private var generation = 0L
    private var run: RunRef? = null
    private var finished = false
    var acceptingControls = false
        private set

    init {
        isVisible = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        add(JBLabel("Debugger"))
        add(status)
        add(location)
        add(access)
        add(JBScrollPane(logs))
        add(runControls)
        evidence?.let(::add)
        detach?.let { handler -> runControls.add(button("Detach", handler)) }
        stop?.let { handler -> runControls.add(button("Stop", handler)) }
    }

    /** Creates the receiver for one reviewed debugger launch or attach. */
    fun observe(): IntellijDebuggerObserver {
        val owner = ++generation
        logs.text = ""
        access.text = ""
        finished = false
        return { next ->
            ApplicationManager.getApplication().invokeLater {
                if (owner == generation && !finished) accept(next)
            }
        }
    }

    fun close() {
        generation++
        evidence?.close()
    }

    private fun button(
        title: String,
        handler: suspend (RunRef) -> Unit,
    ) = JButton(title).apply {
        addActionListener {
            run?.takeIf { acceptingControls }?.let { selected -> requests.action { handler(selected) } }
        }
    }

    private fun accept(update: IntellijDebuggerUpdate) {
        run = update.run
        isVisible = true
        finished = update.finished
        acceptingControls = !finished
        update.state?.let { state ->
            val selected = update.run
            status.text = "$state · ${selected.role} · ${selected.destinationId} · ${selected.build.identity}"
            location.text = update.detail.orEmpty()
        }
        update.access?.let { access.text = it }
        update.log?.let {
            logs.append(it)
            val limit = 16_384
            if (logs.document.length > limit) logs.replaceRange("", 0, logs.document.length - limit)
        }
        runControls.isVisible = acceptingControls
        evidence?.accept(update)
        changed()
    }
}
