package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementSet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementVariant
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.table.DefaultTableModel

internal data class IntellijMeasurementSelection(
    val query: BuildMeasurementQuery,
    var binding: BuildMeasurementBinding? = null,
)

internal fun openBuildMeasurement(
    project: Project,
    adapter: IntellijAdapter,
    measurement: IntellijMeasurementSelection,
) {
    val requests = project.service<IntellijRequests>()
    requests.action {
        val sections = requests.read { it.measurements(measurement.query) }
        withContext(Dispatchers.EDT) {
            if (!project.isDisposed && adapter.snapshots().any { it.workspace == measurement.query.workspace }) {
                showMeasurements(project, measurement.query.itemSelector.trimStart(':'), sections, measurement)
            }
        }
    }
}

private fun showMeasurements(
    project: Project,
    owner: String,
    measurements: BuildMeasurementSet,
    selection: IntellijMeasurementSelection,
) {
    val manager = FileEditorManager.getInstance(project)
    val existing =
        manager.openFiles.filterIsInstance<SargaEditorFile>().firstOrNull {
            it.view is IntellijMeasurementView
        }
    if (existing != null) manager.closeFile(existing)
    val view = IntellijMeasurementView(owner, measurements, selection)
    manager.openFile(SargaEditorFile(measurements.title, view, null), true)
}

internal class IntellijMeasurementView(
    owner: String,
    measurements: BuildMeasurementSet,
    private val selection: IntellijMeasurementSelection,
) : JPanel(BorderLayout(JBUI.scale(SECTION_GAP), JBUI.scale(SECTION_GAP))) {
    private val variant =
        ComboBox(measurements.variants.toTypedArray()).apply {
            accessibleContext.accessibleName = "Variant"
            renderer =
                object : DefaultListCellRenderer() {
                    override fun getListCellRendererComponent(
                        list: JList<*>,
                        value: Any?,
                        index: Int,
                        selected: Boolean,
                        focus: Boolean,
                    ) = super.getListCellRendererComponent(
                        list,
                        (value as? BuildMeasurementVariant)?.label.orEmpty(),
                        index,
                        selected,
                        focus,
                    )
                }
            val current = measurements.variants.indexOfFirst { it.binding.variant == selection.binding?.variant }
            selectedIndex = current.coerceAtLeast(0)
        }
    private val groups =
        JBList<String>().apply {
            accessibleContext.accessibleName = "Measurement sections"
            selectionMode = ListSelectionModel.SINGLE_SELECTION
        }
    private val heading = JBLabel()
    private val position = JBLabel()
    private val model =
        object : DefaultTableModel(arrayOf<Any>("Parameter", "Value", "Unit"), 0) {
            override fun isCellEditable(
                row: Int,
                column: Int,
            ): Boolean = false
        }
    private val previous = JButton("Previous").apply { addActionListener { move(-1) } }
    private val next = JButton("Next").apply { addActionListener { move(1) } }

    init {
        border = JBUI.Borders.empty(FORM_PADDING)
        add(
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(JBLabel(owner))
                add(JBLabel(measurements.title).apply { font = JBUI.Fonts.label().deriveFont(TITLE_SIZE) })
                add(moduleField("Variant", variant))
            },
            BorderLayout.NORTH,
        )
        add(
            JBSplitter(false, NAVIGATION_WIDTH).apply {
                firstComponent = JBScrollPane(groups)
                secondComponent =
                    JPanel(BorderLayout()).apply {
                        add(heading, BorderLayout.NORTH)
                        add(JBScrollPane(JBTable(model)), BorderLayout.CENTER)
                        add(
                            JPanel(FlowLayout(FlowLayout.TRAILING)).apply {
                                add(previous)
                                add(position)
                                add(next)
                            },
                            BorderLayout.SOUTH,
                        )
                    }
            },
            BorderLayout.CENTER,
        )
        groups.addListSelectionListener { if (!it.valueIsAdjusting) updateValues() }
        variant.addActionListener { updateVariant() }
        updateVariant()
    }

    private fun updateVariant() {
        val choice = variant.selectedItem as? BuildMeasurementVariant ?: return
        selection.binding = choice.binding
        groups.setListData(choice.sections.map { it.title }.toTypedArray())
        groups.selectedIndex = 0
        updateValues()
    }

    private fun move(delta: Int) {
        groups.selectedIndex = (groups.selectedIndex + delta).coerceIn(0, (groups.model.size - 1).coerceAtLeast(0))
    }

    private fun updateValues() {
        val pages = (variant.selectedItem as? BuildMeasurementVariant)?.sections.orEmpty()
        val index = groups.selectedIndex
        val page = pages.getOrNull(index)
        heading.text = page?.title ?: "No measurement values"
        model.rowCount = 0
        page?.values.orEmpty().forEach { model.addRow(arrayOf(it.name, it.value, it.unit.orEmpty())) }
        position.text = if (index >= 0) "${index + 1} of ${pages.size}" else ""
        previous.isEnabled = index > 0
        next.isEnabled = index >= 0 && index < pages.lastIndex
    }

    private companion object {
        const val FORM_PADDING = 20
        const val SECTION_GAP = 12
        const val TITLE_SIZE = 22f
        const val NAVIGATION_WIDTH = 0.26f
    }
}
