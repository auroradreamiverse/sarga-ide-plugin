package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleParent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.nio.file.Path
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

internal fun openScaffoldModuleForm(
    project: Project,
    workspace: WorkspaceRef,
    label: String,
) {
    val requests = project.service<IntellijRequests>()
    requests.action {
        val options = requests.read { it.moduleChoices(workspace) }
        check(options.workspace == workspace) { "The selected Sarga project changed. Open New Module again." }
        withContext(Dispatchers.EDT) {
            if (project.isDisposed) return@withContext
            showModuleForm(FileEditorManager.getInstance(project), options, label)
        }
    }
}

private fun showModuleForm(
    manager: FileEditorManager,
    options: ScaffoldModuleContext,
    label: String,
) {
    val previous =
        manager.openFiles.filterIsInstance<SargaEditorFile>().firstOrNull { editor ->
            (editor.view as? IntellijScaffoldModuleForm)?.workspace?.root == options.workspace.root
        }
    if (previous != null) {
        val existing = (previous.view as IntellijScaffoldModuleForm).workspace
        if (existing.id == options.workspace.id && existing.revision >= options.workspace.revision) {
            manager.openFile(previous, true)
            return
        }
        manager.closeFile(previous)
    }
    lateinit var file: SargaEditorFile
    file =
        SargaEditorFile(
            "New Sarga Module",
            IntellijScaffoldModuleForm(options, label) { manager.closeFile(file) },
            null,
        )
    manager.openFile(file, true)
}

internal class IntellijScaffoldModuleForm(
    options: ScaffoldModuleContext,
    label: String,
    cancel: () -> Unit,
) : JPanel(BorderLayout()) {
    val workspace = options.workspace
    private val dialect = if (options.dialect == SourceDialect.JAVA) "Java" else "Kotlin"
    private val root = Path.of(workspace.root)
    private val parents =
        ComboBox(options.parents.toTypedArray()).apply {
            renderer =
                moduleRenderer { value ->
                    (value as? ScaffoldModuleParent)?.let { if (it.id == ":") "Project root" else it.id }.orEmpty()
                }
        }
    private val layouts =
        ComboBox(options.layouts.toTypedArray()).apply {
            renderer = moduleRenderer { (it as? ScaffoldModuleOption)?.label.orEmpty() }
        }
    private val moduleName = JBTextField()
    private val destination = JBLabel()
    private val problem = JBLabel().apply { foreground = UIManager.getColor("Component.errorFocusOutlineColor") }

    init {
        border = JBUI.Borders.empty(FORM_PADDING)
        add(
            JBLabel("New Sarga Module").apply { font = JBUI.Fonts.label().deriveFont(JBUI.scale(TITLE_SIZE)) },
            BorderLayout.NORTH,
        )
        val tabs = JBTabbedPane()
        tabs.addTab("Details", details(label))
        tabs.addTab("Review Files", JPanel())
        tabs.setEnabledAt(1, false)
        add(tabs, BorderLayout.CENTER)
        add(
            JPanel(FlowLayout(FlowLayout.TRAILING, JBUI.scale(FIELD_SPACING), 0)).apply {
                add(JButton("Cancel").apply { addActionListener { cancel() } })
                add(JButton("Review Files").apply { isEnabled = false })
            },
            BorderLayout.SOUTH,
        )
        parents.addActionListener { showDestination() }
        moduleName.document.addDocumentListener(
            object : DocumentListener {
                override fun insertUpdate(event: DocumentEvent) = showDestination()

                override fun removeUpdate(event: DocumentEvent) = showDestination()

                override fun changedUpdate(event: DocumentEvent) = showDestination()
            },
        )
        showDestination()
    }

    private fun details(label: String): JComponent {
        val form =
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = JBUI.Borders.emptyTop(FIELD_SPACING)
                add(moduleField("Project", JBLabel("$label · $dialect")))
                add(moduleField("Parent", parents))
                add(moduleField("Name", moduleName))
                add(moduleField("Starter", layouts))
                add(moduleField("Source syntax", JBLabel("$dialect · inherited from project")))
                add(moduleField("Gradle Wrapper", JBLabel("Use the project’s wrapper")))
                add(moduleField("Destination", destination))
                add(problem)
            }
        return JBScrollPane(JPanel(BorderLayout()).apply { add(form, BorderLayout.NORTH) })
    }

    private fun showDestination() {
        val parent = parents.selectedItem as? ScaffoldModuleParent
        val entered = moduleName.text
        val invalid = entered.isNotEmpty() && !MODULE_NAME.matches(entered)
        problem.text = if (invalid) "Use letters, numbers, hyphens, or underscores in the module name." else ""
        destination.text =
            if (parent == null || entered.isEmpty() || invalid) {
                ""
            } else {
                root.relativize(Path.of(parent.directory).resolve(entered)).joinToString("/")
            }
    }
}

private fun moduleField(
    title: String,
    control: JComponent,
): JComponent =
    JPanel(BorderLayout(JBUI.scale(FIELD_SPACING), 0)).apply {
        val label = JBLabel(title)
        label.preferredSize = Dimension(JBUI.scale(LABEL_WIDTH), label.preferredSize.height)
        label.labelFor = control
        control.accessibleContext.accessibleName = title
        border = JBUI.Borders.emptyBottom(FIELD_SPACING)
        add(label, BorderLayout.WEST)
        add(control, BorderLayout.CENTER)
    }

private fun moduleRenderer(label: (Any?) -> String) =
    object : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(
            list: JList<*>,
            value: Any?,
            index: Int,
            selected: Boolean,
            focus: Boolean,
        ): Component = super.getListCellRendererComponent(list, label(value), index, selected, focus)
    }

private const val FORM_PADDING = 24
private const val LABEL_WIDTH = 174
private const val FIELD_SPACING = 12
private const val TITLE_SIZE = 22f
private val MODULE_NAME = Regex("[a-zA-Z0-9][a-zA-Z0-9_-]*")
