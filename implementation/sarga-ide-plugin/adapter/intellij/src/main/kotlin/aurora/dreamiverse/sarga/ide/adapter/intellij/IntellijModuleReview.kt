package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileHash
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModulePlan
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.MouseEvent
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.table.DefaultTableModel

internal class IntellijModuleReview(
    goBack: () -> Unit,
    create: () -> Unit,
) : JPanel(BorderLayout()) {
    private val reviewParent = JBLabel()
    private val starter = JBLabel()
    private val reviewName = JBLabel()
    private val dialect = JBLabel()
    private val gradlePath = JBLabel()
    private val rows =
        object : DefaultTableModel(arrayOf<Any>("Change", "Path"), 0) {
            override fun isCellEditable(
                row: Int,
                column: Int,
            ) = false
        }
    private val fingerprints = mutableListOf<String?>()
    private val back = JButton("Back").apply { addActionListener { goBack() } }
    private val createModule = JButton("Create Module").apply { addActionListener { create() } }

    init {
        add(
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = JBUI.Borders.emptyTop(REVIEW_TOP_PADDING)
                add(moduleField("Parent", reviewParent))
                add(moduleField("Starter", starter))
                add(moduleField("Module name", reviewName))
                add(moduleField("Source syntax", dialect))
                add(moduleField("Gradle path", gradlePath))
                add(moduleField("Gradle Wrapper", JBLabel("Use the project’s wrapper")))
            },
            BorderLayout.NORTH,
        )
        val table =
            object : JBTable(rows) {
                override fun getToolTipText(event: MouseEvent): String? =
                    fingerprints.getOrNull(rowAtPoint(event.point))
            }
        add(JBScrollPane(table), BorderLayout.CENTER)
        add(
            JPanel(FlowLayout(FlowLayout.LEADING)).apply {
                add(back)
                add(createModule.apply { isEnabled = false })
            },
            BorderLayout.SOUTH,
        )
    }

    fun show(
        plan: ScaffoldModulePlan,
        starterLabel: String,
        syntax: String,
    ) {
        creating(false)
        reviewParent.text = if (plan.selection.parent.id == ":") "Project root" else plan.selection.parent.id
        starter.text = starterLabel
        reviewName.text = plan.selection.name
        dialect.text = "$syntax · inherited from project"
        gradlePath.text = plan.module.id
        fingerprints.clear()
        rows.rowCount = 0
        for (file in plan.files) {
            rows.addRow(arrayOf(if (file.before == null) "Create" else "Update", file.relativePath))
            val before = file.before?.let { "Before ${it.display()} · " }.orEmpty()
            fingerprints.add("${before}After ${file.after.display()}")
        }
        for (path in plan.directories) {
            rows.addRow(arrayOf("Folder", path))
            fingerprints.add(null)
        }
        plan.module.targetId?.let {
            rows.addRow(arrayOf("Register", it))
            fingerprints.add(null)
        }
    }

    fun creating(value: Boolean) {
        back.isEnabled = !value
        createModule.isEnabled = !value
    }

    private fun FileHash.display() = "$algorithm $digest"
}

private const val REVIEW_TOP_PADDING = 12
