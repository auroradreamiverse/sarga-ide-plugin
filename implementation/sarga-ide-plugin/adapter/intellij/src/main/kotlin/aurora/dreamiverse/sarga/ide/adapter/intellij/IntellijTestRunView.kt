package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import com.intellij.ui.components.JBScrollPane
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JPanel

/** One editor for selecting and reviewing tests from the current SDK catalogue. */
internal class IntellijTestRunView(
    tests: List<TestCaseRef>,
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
    submit: suspend (List<TestCaseRef>) -> Unit,
) {
    private val cases = tests.associateWith { JCheckBox(it.id) }
    private val run = JButton("Run Tests")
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
            run.isEnabled = false
            requests.action {
                try {
                    submit(selection)
                } finally {
                    com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                        updateRun()
                    }
                }
            }
        }
        content.add(run)
        component = JBScrollPane(content)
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
        run.isEnabled = cases.values.any { it.isSelected }
    }
}
