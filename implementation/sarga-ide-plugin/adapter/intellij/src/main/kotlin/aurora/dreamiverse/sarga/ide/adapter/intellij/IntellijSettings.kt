package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSettings
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSettingsPage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSettingsRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JToggleButton

@Service(Service.Level.PROJECT)
internal class IntellijSettings(
    private val owner: Project,
) {
    private val fileEditor get() = FileEditorManager.getInstance(owner)
    private var file: SargaEditorFile? = null
    private var view: SettingsView? = null
    private var sequence = 0

    fun open(project: ProjectSnapshot?) {
        val existing = file
        if (existing != null && fileEditor.isFileOpen(existing)) {
            select(project)
            fileEditor.openFile(existing, true)
            return
        }
        val tools =
            IntellijToolSettings(
                owner,
                owner.service<IntellijRequests>(),
                owner.service<IntellijEvidenceViews>(),
                { view?.selectedToolsWorkspace() },
                { view?.let { load(it, it.snapshot()) } },
            )
        val panel = SettingsView(project, tools)
        val editor = SargaEditorFile("Sarga Settings", panel.component, null)
        file = editor
        view = panel
        fileEditor.openFile(editor, true)
        load(panel, project)
    }

    fun select(project: ProjectSnapshot?) {
        val current = view ?: return
        if (file?.let(fileEditor::isFileOpen) != true) return
        if (current.update(project) || current.selectedToolsWorkspace() != null) load(current, project)
    }

    private fun load(
        panel: SettingsView,
        project: ProjectSnapshot?,
    ) {
        val request = ++sequence
        val workspace = project?.workspace ?: return
        val requests = owner.service<IntellijRequests>()
        requests.action {
            val result =
                runCatching {
                    val model = requests.read { it.projectSettings(workspace) }
                    check(model.workspace == workspace) { "Sarga returned another project revision." }
                    model
                }.onFailure { if (it is CancellationException || it is Error) throw it }
            withContext(Dispatchers.EDT) {
                if (request == sequence && file?.let(fileEditor::isFileOpen) == true) panel.accept(result)
            }
        }
    }
}

private class SettingsView(
    private var project: ProjectSnapshot?,
    private val tools: IntellijToolSettings,
) {
    private var model: ProjectSettings? = null
    private var page = 0
    private var issue: String? = null
    private var record: String? = null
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

    fun snapshot(): ProjectSnapshot? = project

    fun selectedToolsWorkspace() =
        project?.workspace?.takeIf { projectScope.isSelected && model?.pages?.getOrNull(page)?.title == "Tools" }

    fun update(project: ProjectSnapshot?): Boolean {
        val previous = this.project?.workspace
        if (previous != project?.workspace) {
            model = null
            issue = null
            if (previous?.root != project?.workspace?.root) record = null
        }
        this.project = project
        if (projectScope.isSelected) render()
        return previous != project?.workspace
    }

    fun accept(result: Result<ProjectSettings>) {
        model = result.getOrNull()
        issue = result.exceptionOrNull()?.message
        if (projectScope.isSelected) render()
    }

    private fun render() {
        settings.removeAll()
        if (globalScope.isSelected) {
            heading.text = "Global Defaults"
            field("Java home", System.getProperty("java.home"), "IDE runtime")
            field("Editor runtime", "Java ${System.getProperty("java.version")}", "IntelliJ IDEA")
            settings.add(JBLabel("Shared SDK, tool and Gradle defaults are read-only with this Sarga SDK."))
        } else {
            val current = project
            heading.text = current?.workspace?.id ?: "Project"
            if (current == null) {
                settings.add(JBLabel("Open a Sarga project to see its settings."))
            } else {
                renderProject(current)
            }
        }
        settings.revalidate()
        settings.repaint()
    }

    private fun renderProject(project: ProjectSnapshot) {
        val pages = model?.pages.orEmpty()
        val current = pages.getOrNull(page)
        if (current == null) {
            val dialect = if (project.dialect == SourceDialect.JAVA) "Java" else "Kotlin"
            field("Source syntax", dialect, "Project declaration")
            val sdk = project.active?.sdk
            field("Active SDK", sdk ?: "Default SDK", if (sdk == null) "Sarga default" else "Project target")
            issue?.let { settings.add(JBLabel(it)) }
            return
        }
        val sections = JPanel(FlowLayout(FlowLayout.LEADING))
        for ((index, section) in pages.withIndex()) {
            val tab =
                JButton(section.title).apply {
                    isEnabled = index != page
                    addActionListener {
                        page = index
                        record = null
                        render()
                    }
                }
            sections.add(tab)
        }
        settings.add(sections)
        val versions = model?.toolVersions
        if (current.title == "Tools" && versions != null) {
            settings.add(tools.panel(project.workspace, versions))
            return
        }
        renderRecords(current)
    }

    private fun renderRecords(current: ProjectSettingsPage) {
        val selected = current.records.firstOrNull { it.id == record } ?: current.records.firstOrNull()
        if (current.records.size > 1) {
            val choose = ComboBox(current.records.map(ProjectSettingsRecord::label).toTypedArray())
            choose.accessibleContext.accessibleName = "Selection"
            choose.selectedIndex = current.records.indexOf(selected)
            choose.addActionListener {
                record = current.records.getOrNull(choose.selectedIndex)?.id
                render()
            }
            settings.add(choose)
        }
        if (selected == null) settings.add(JBLabel("No declarations in this scope."))
        selected?.fields?.forEach { field(it.label, it.values.ifEmpty { listOf("Unavailable") }, it.source) }
        settings.add(JBLabel(current.reason ?: "Project settings are read-only with this Sarga SDK."))
    }

    private fun field(
        name: String,
        value: String,
        source: String,
    ) = field(name, listOf(value), source)

    private fun field(
        name: String,
        values: List<String>,
        source: String,
    ) {
        settings.add(JBLabel(name))
        values.forEach { value ->
            settings.add(
                JBLabel(value).apply {
                    accessibleContext.accessibleName =
                        "$name, $source"
                },
            )
        }
        settings.add(JBLabel(source).apply { foreground = JBUI.CurrentTheme.Label.disabledForeground() })
    }
}
