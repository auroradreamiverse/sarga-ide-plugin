package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldLayoutOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectType
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JList
import javax.swing.JPanel

private const val FORM_PADDING = 24
private const val LABEL_GAP = 4
private const val FIELD_SPACING = 12

internal class NewSargaProjectFormAction :
    DumbAwareAction("New Project", "Create a Sarga project", AllIcons.General.Add) {
    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val requests = project.service<IntellijRequests>()
        requests.action {
            val catalogue = requests.read(SargaWorkflowServer::projectTypes)
            withContext(Dispatchers.EDT) {
                if (project.isDisposed) return@withContext
                val manager = FileEditorManager.getInstance(project)
                val existing =
                    manager.openFiles.firstOrNull { it is SargaEditorFile && it.view is IntellijScaffoldProjectForm }
                val file =
                    existing ?: SargaEditorFile("New Sarga Project", IntellijScaffoldProjectForm(catalogue), null)
                manager.openFile(file, true)
            }
        }
    }
}

internal class IntellijScaffoldProjectForm(
    catalogue: ScaffoldProjectCatalogue,
) : JPanel(BorderLayout()) {
    private val types =
        ComboBox(catalogue.projectTypes.toTypedArray()).apply {
            renderer = scaffoldChoiceRenderer { (it as? ScaffoldProjectType)?.label.orEmpty() }
        }
    private val layoutOptions = DefaultComboBoxModel<ScaffoldLayoutOption>()
    private val layouts =
        ComboBox(layoutOptions).apply {
            renderer = scaffoldChoiceRenderer { (it as? ScaffoldLayoutOption)?.label.orEmpty() }
        }
    private val layoutField = field("Layout", layouts)

    init {
        val fields =
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = JBUI.Borders.empty(FORM_PADDING)
                add(field("Project type", types))
                add(layoutField)
            }
        add(fields, BorderLayout.NORTH)
        types.addActionListener { updateLayouts() }
        updateLayouts()
    }

    private fun updateLayouts() {
        val options = (types.selectedItem as? ScaffoldProjectType)?.layouts.orEmpty()
        layoutOptions.removeAllElements()
        layoutOptions.addAll(options)
        layoutOptions.selectedItem = options.firstOrNull()
        layoutField.isVisible = options.size > 1
    }
}

private fun field(
    name: String,
    control: ComboBox<*>,
) = JPanel(BorderLayout(0, JBUI.scale(LABEL_GAP))).apply {
    border = JBUI.Borders.emptyBottom(FIELD_SPACING)
    add(JBLabel(name).apply { labelFor = control }, BorderLayout.NORTH)
    add(control, BorderLayout.CENTER)
}

private fun scaffoldChoiceRenderer(label: (Any?) -> String) =
    object : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(
            list: JList<*>,
            value: Any?,
            index: Int,
            selected: Boolean,
            focus: Boolean,
        ): Component = super.getListCellRendererComponent(list, label(value), index, selected, focus)
    }
