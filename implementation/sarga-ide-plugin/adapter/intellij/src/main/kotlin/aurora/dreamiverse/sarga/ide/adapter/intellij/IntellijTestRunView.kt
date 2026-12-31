package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import com.intellij.openapi.application.EDT
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.SwingUtilities

/** One editor for selecting and reviewing tests from the current SDK catalogue. */
internal class IntellijTestRunView(
    tests: List<TestCaseRef>,
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
    private val openEvidence: suspend (ArtefactRef) -> Unit,
    private val retry: suspend (TestCaseResult, IntellijTestRunView) -> Unit,
    submit: suspend (List<TestCaseRef>, IntellijTestRunView) -> Unit,
) {
    private val cases = tests.associateWith { JCheckBox(it.id) }
    private val run = JButton("Run Tests")
    private val status = JLabel()
    private val progress = JProgressBar(0, 100).apply { isVisible = false }
    private val results = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val attempts = linkedMapOf<String, TestRunResult>()
    private var running = false
    val component: JBScrollPane

    init {
        val content = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
        content.add(JLabel("Run Tests"))
        content.add(JButton("Select All").apply { addActionListener { select(tests) } })
        tests.groupBy(TestCaseRef::suite).forEach { (suite, members) ->
            content.add(JLabel(suite))
            content.add(JButton("Select Suite").apply { addActionListener { select(members) } })
            members.forEach { test -> content.add(row(test)) }
        }
        run.isEnabled = false
        run.addActionListener {
            val selection = cases.filterValues { it.isSelected }.keys.toList()
            execute { submit(selection, this) }
        }
        content.add(run)
        content.add(status)
        content.add(progress)
        content.add(results)
        component = JBScrollPane(content)
    }

    private fun execute(action: suspend IntellijTestRunView.() -> Unit) {
        if (running) return
        running = true
        updateRun()
        status.text = "Reviewing selected tests…"
        requests.action {
            try {
                action()
            } finally {
                withContext(Dispatchers.EDT) {
                    running = false
                    updateRun()
                }
            }
        }
    }

    fun report(
        update: SargaProgress? = null,
        result: TestRunResult? = null,
    ) {
        SwingUtilities.invokeLater {
            update?.let {
                status.text = listOfNotNull(it.stage, it.phase?.name, it.detail).joinToString(" · ")
                progress.isVisible = it.progress != null
                progress.value = it.progress ?: 0
            }
            if (result != null) {
                attempts[result.id] = result
                showResults()
            }
        }
    }

    private fun showResults() {
        results.removeAll()
        for (attempt in attempts.values) {
            attempt.diagnostics.forEach { results.add(JLabel(it.description())) }
            for (cell in attempt.cases) {
                results.add(JBTextArea(describeTestCell(cell)).apply { isEditable = false })
                val uri = cell.test.source?.uri ?: cell.test.native?.source
                if (uri != null) {
                    results.add(
                        JButton("Open Source").apply {
                            addActionListener { requests.action { views.source(uri, cell.test.source) } }
                        },
                    )
                }
                if (cell.status in retryableTestStatuses) {
                    results.add(
                        JButton("Retry").apply {
                            addActionListener { execute { retry(cell, this) } }
                        },
                    )
                }
                cell.evidence.forEach { ref ->
                    results.add(
                        JButton(ref.format).apply {
                            addActionListener { requests.action { openEvidence(ref) } }
                        },
                    )
                }
            }
        }
        results.revalidate()
        results.repaint()
    }

    private fun row(test: TestCaseRef): JPanel =
        JPanel().apply {
            val check = cases.getValue(test)
            check.addActionListener { updateRun() }
            add(check)
            val uri = test.source?.uri ?: test.native?.source
            if (uri != null) {
                add(
                    JButton("Open Source").apply {
                        addActionListener { requests.action { views.source(uri, test.source) } }
                    },
                )
            }
        }

    private fun select(tests: List<TestCaseRef>) {
        val selected = tests.toSet()
        cases.forEach { (test, box) -> box.isSelected = test in selected }
        updateRun()
    }

    private fun updateRun() {
        run.isEnabled = !running && cases.values.any { it.isSelected }
    }
}
