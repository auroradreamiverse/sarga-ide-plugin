package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JPanel
import javax.swing.JToggleButton

@Service(Service.Level.PROJECT)
internal class IntellijSettings(
    private val owner: Project,
) {
    private val fileEditor get() = FileEditorManager.getInstance(owner)
    private var file: SargaEditorFile? = null
    private var view: SettingsView? = null

    fun open(project: ProjectSnapshot?) {
        val existing = file
        if (existing != null && fileEditor.isFileOpen(existing)) {
            view?.update(project)
            fileEditor.openFile(existing, true)
            return
        }
        val panel = SettingsView(project)
        val editor = SargaEditorFile("Sarga Settings", panel.component, null)
        file = editor
        view = panel
        fileEditor.openFile(editor, true)
    }

    fun select(project: ProjectSnapshot?) {
        if (file?.let(fileEditor::isFileOpen) == true) view?.update(project)
    }
}

private class SettingsView(
    private var project: ProjectSnapshot?,
) {
    private val heading = JBLabel()
    private val settings =
        JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(8)
        }
    private val projectScope = JToggleButton("Project")
    private val globalScope = JToggleButton("Global Defaults")
    val component =
        JPanel(BorderLayout()).apply {
            add(
                JPanel(BorderLayout()).apply {
                    border = JBUI.Borders.empty(8)
                    add(
                        JPanel(FlowLayout(FlowLayout.LEADING)).apply {
                            add(projectScope)
                            add(globalScope)
                        },
                        BorderLayout.NORTH,
                    )
                    add(heading, BorderLayout.SOUTH)
                },
                BorderLayout.NORTH,
            )
            add(JBScrollPane(settings), BorderLayout.CENTER)
        }

    init {
        ButtonGroup().apply {
            add(projectScope)
            add(globalScope)
        }
        projectScope.isSelected = project != null
        globalScope.isSelected = project == null
        projectScope.addActionListener { render() }
        globalScope.addActionListener { render() }
        render()
    }

    fun update(project: ProjectSnapshot?) {
        this.project = project
        if (projectScope.isSelected) render()
    }

    private fun render() {
        settings.removeAll()
        if (globalScope.isSelected) {
            heading.text = "Global Defaults"
            field("Java home", System.getProperty("java.home"), "IDE runtime")
            field("Editor runtime", "Java ${System.getProperty("java.version")}", "IntelliJ IDEA")
        } else {
            val current = project
            heading.text = current?.workspace?.id ?: "Project"
            if (current == null) {
                settings.add(JBLabel("Open a Sarga project to see its settings."))
            } else {
                val dialect = if (current.dialect == SourceDialect.JAVA) "Java" else "Kotlin"
                field("Source syntax", dialect, "Project declaration")
                val sdk = current.active?.sdk
                field("Active SDK", sdk ?: "Default SDK", if (sdk == null) "Sarga default" else "Project target")
            }
        }
        settings.revalidate()
        settings.repaint()
    }

    private fun field(
        name: String,
        value: String,
        source: String,
    ) {
        settings.add(JBLabel(name))
        settings.add(JBLabel(value).apply { accessibleContext.accessibleName = "$name, $source" })
        settings.add(JBLabel(source).apply { foreground = JBUI.CurrentTheme.Label.disabledForeground() })
    }
}
