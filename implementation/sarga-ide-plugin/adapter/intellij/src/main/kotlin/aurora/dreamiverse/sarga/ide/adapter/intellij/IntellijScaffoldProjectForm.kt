package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldLayoutOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProfileOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectType
import com.intellij.icons.AllIcons
import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import java.awt.GridLayout
import java.nio.file.Path
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.DefaultTableModel

private const val FORM_PADDING = 24
private const val LABEL_GAP = 4
private const val FIELD_SPACING = 12
private const val FORM_COLUMNS = 3
private const val REVIEW_INDEX = 1
private const val TITLE_SIZE = 22f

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
                val file = existing ?: IntellijScaffoldProjectForm(project, catalogue, requests).editorFile()
                manager.openFile(file, true)
            }
        }
    }
}

internal class IntellijScaffoldProjectForm(
    private val project: Project,
    private val catalogue: ScaffoldProjectCatalogue,
    private val requests: IntellijRequests,
) : JPanel(BorderLayout()),
    Disposable {
    private val inputs = IntellijScaffoldInputs(project, catalogue, ::invalidateReview)
    private val tabs = JBTabbedPane()
    private val review = IntellijScaffoldReview()
    private val problem = JBLabel()
    private val reviewButton = JButton("Review Files")
    private var pending: Job? = null
    private var reviewed: ScaffoldProjectReview? = null
    private var disposed = false

    init {
        border = JBUI.Borders.empty(FORM_PADDING)
        add(
            JBLabel("New Sarga Project").apply { font = JBUI.Fonts.label().deriveFont(JBUI.scale(TITLE_SIZE)) },
            BorderLayout.NORTH,
        )
        tabs.addTab("Details", details())
        tabs.addTab("Review Files", review.component({ tabs.selectedIndex = 0 }, ::createProject))
        add(tabs, BorderLayout.CENTER)
        invalidateReview()
    }

    fun editorFile() = SargaEditorFile("New Sarga Project", this, this)

    private fun details(): JComponent {
        reviewButton.addActionListener { reviewFiles() }
        return JPanel(BorderLayout()).apply {
            val form =
                JPanel().apply {
                    layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
                    border = JBUI.Borders.emptyTop(FIELD_SPACING)
                    add(inputs.component)
                    add(problem)
                    add(
                        JPanel(
                            java.awt.FlowLayout(java.awt.FlowLayout.LEADING, 0, FIELD_SPACING),
                        ).apply { add(reviewButton) },
                    )
                }
            add(JBScrollPane(JPanel(BorderLayout()).apply { add(form, BorderLayout.NORTH) }), BorderLayout.CENTER)
        }
    }

    private fun invalidateReview() {
        pending?.cancel()
        reviewed = null
        tabs.selectedIndex = 0
        tabs.setEnabledAt(REVIEW_INDEX, false)
        problem.text = ""
        reviewButton.isEnabled = true
    }

    private fun reviewFiles() {
        val selection =
            runCatching(inputs::selection).getOrElse { failure ->
                problem.text = failure.message
                return
            }
        pending?.cancel()
        reviewButton.isEnabled = false
        pending =
            requests.launchOperation {
                val result = runCatching { requests.read { it.reviewNewProject(selection) } }
                result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                withContext(Dispatchers.EDT) {
                    reviewButton.isEnabled = true
                    result.fold(
                        onSuccess = { plan ->
                            reviewed = plan
                            review.show(plan)
                            tabs.setEnabledAt(REVIEW_INDEX, true)
                            tabs.selectedIndex = REVIEW_INDEX
                        },
                        onFailure = { failure ->
                            problem.text = failure.message ?: "Sarga could not review the project."
                        },
                    )
                }
            }
    }

    private fun createProject() {
        val plan = reviewed ?: return
        reviewed = null
        tabs.setEnabledAt(0, false)
        review.creating()
        requests.launchOperation {
            val result =
                runCatching {
                    requests.requireTrust()
                    requests
                        .read { it.createNewProject(ScaffoldProjectApproval(plan.selection, plan.revision)) }
                        .also { check(it == plan.destination) { "Sarga returned a different project destination." } }
                }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            withContext(Dispatchers.EDT) {
                if (disposed || project.isDisposed) return@withContext
                tabs.setEnabledAt(0, true)
                result.fold(::projectCreated) { failure ->
                    invalidateReview()
                    review.back.isEnabled = true
                    problem.text = failure.message ?: "Sarga could not create the project."
                }
            }
        }
    }

    private fun projectCreated(root: java.net.URI) {
        val path = Path.of(root)
        val base = project.basePath?.let { runCatching { Path.of(it).toRealPath() }.getOrNull() }
        val inside = base != null && path.startsWith(base)
        val open: (() -> Unit)? = if (inside) null else ({ ProjectUtil.openOrImport(path, project, true) })
        review.created(path, open)
        if (inside) {
            project.messageBus.syncPublisher(IntellijInventoryListener.TOPIC).scaffoldCreated(root)
            VfsUtil.markDirtyAndRefresh(true, true, true, path.parent.toFile())
        }
    }

    override fun dispose() {
        disposed = true
        pending?.cancel()
    }
}

private class IntellijScaffoldInputs(
    private val project: Project,
    private val catalogue: ScaffoldProjectCatalogue,
    private val changed: () -> Unit,
) {
    private val types =
        ComboBox(catalogue.projectTypes.toTypedArray()).apply {
            renderer = scaffoldChoiceRenderer { (it as? ScaffoldProjectType)?.label.orEmpty() }
        }
    private val layoutOptions = DefaultComboBoxModel<ScaffoldLayoutOption>()
    private val layouts =
        ComboBox(layoutOptions).apply {
            renderer = scaffoldChoiceRenderer { (it as? ScaffoldLayoutOption)?.label.orEmpty() }
        }
    private val syntaxOptions = DefaultComboBoxModel<String>()
    private val syntax =
        ComboBox(syntaxOptions).apply {
            renderer =
                scaffoldChoiceRenderer { syntaxLabel(it as? String) }
        }
    private val profileOptions = DefaultComboBoxModel<ScaffoldProfileOption>()
    private val profiles =
        ComboBox(profileOptions).apply {
            renderer = scaffoldChoiceRenderer { (it as? ScaffoldProfileOption)?.label.orEmpty() }
        }
    private val locationInput =
        JBTextField(project.basePath.orEmpty()).apply {
            isEditable = false
            accessibleContext.accessibleName = "Location"
        }
    private val nameInput = JBTextField()
    private val folderPanel = JPanel(GridLayout(0, FORM_COLUMNS, FIELD_SPACING, LABEL_GAP))
    private val folderValues = mutableMapOf<String, String>()
    private val folderControls = mutableMapOf<String, JBTextField>()
    private val layoutChoices = mutableMapOf<String, String>()
    private val profileChoices = mutableMapOf<String, String>()
    private val layoutField = field("Layout", layouts)
    private val profileField = field("Profile", profiles)
    private var updating = false
    val component =
        JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            add(fields())
            add(folderPanel)
        }

    init {
        bindFields()
        updateLayouts()
    }

    private fun fields(): JComponent {
        val browse =
            JButton("Browse").apply {
                addActionListener {
                    val choice =
                        FileChooser.chooseFile(
                            FileChooserDescriptorFactory.createSingleFolderDescriptor(),
                            project,
                            null,
                        )
                    if (choice != null) locationInput.text = choice.path
                }
            }
        val parent =
            JPanel(BorderLayout(JBUI.scale(LABEL_GAP), 0)).apply {
                add(locationInput, BorderLayout.CENTER)
                add(browse, BorderLayout.EAST)
            }
        val inputs =
            JPanel(GridLayout(0, FORM_COLUMNS, FIELD_SPACING, LABEL_GAP)).apply {
                add(field("Project type", types))
                add(layoutField)
                add(field("Name", nameInput))
                add(field("Syntax", syntax))
                add(field("Location", parent))
                add(profileField)
            }
        return inputs
    }

    private fun bindFields() {
        types.addActionListener { unlessUpdating { updateLayouts() } }
        layouts.addActionListener {
            unlessUpdating {
                val type = types.selectedItem as? ScaffoldProjectType
                val layout = layouts.selectedItem as? ScaffoldLayoutOption
                if (type != null && layout != null) layoutChoices[type.id] = layout.id
                updateFields()
            }
        }
        syntax.addActionListener { unlessUpdating { updateFolders() } }
        profiles.addActionListener {
            unlessUpdating {
                val layout = layouts.selectedItem as? ScaffoldLayoutOption
                val profile = profiles.selectedItem as? ScaffoldProfileOption
                if (layout != null && profile != null) profileChoices[layout.id] = profile.id
            }
        }
        nameInput.onEdit(changed)
        locationInput.onEdit(changed)
    }

    private fun unlessUpdating(change: () -> Unit) {
        if (updating) return
        change()
        changed()
    }

    private fun updateLayouts() {
        val type = types.selectedItem as? ScaffoldProjectType
        val choices = type?.layouts.orEmpty()
        val preferred = type?.id?.let(layoutChoices::get)
        updating = true
        try {
            layoutOptions.replace(choices, choices.firstOrNull { it.id == preferred })
            layoutField.isVisible = choices.size > 1
        } finally {
            updating = false
        }
        updateFields()
    }

    private fun updateFields() {
        val current = layouts.selectedItem as? ScaffoldLayoutOption ?: return
        updating = true
        try {
            syntaxOptions.replace(current.dialects, syntax.selectedItem as? String)
            val preferred = profileChoices[current.id]
            profileOptions.replace(current.profiles, current.profiles.firstOrNull { it.id == preferred })
            profileField.isVisible = current.profiles.isNotEmpty()
        } finally {
            updating = false
        }
        updateFolders()
    }

    private fun updateFolders() {
        val current = layouts.selectedItem as? ScaffoldLayoutOption ?: return
        folderPanel.removeAll()
        folderControls.clear()
        val dialect = syntax.selectedItem as? String
        for (spec in current.folderFields.filter { it.dialects.isEmpty() || dialect in it.dialects }) {
            val input = JBTextField(folderValues[spec.id] ?: spec.suggestedName)
            input.onEdit {
                folderValues[spec.id] = input.text
                changed()
            }
            folderControls[spec.id] = input
            folderPanel.add(field(spec.label, input))
        }
        folderPanel.revalidate()
        folderPanel.repaint()
    }

    fun selection(): ScaffoldProjectSelection {
        val type = checkNotNull(types.selectedItem as? ScaffoldProjectType)
        val current = checkNotNull(layouts.selectedItem as? ScaffoldLayoutOption)
        val dialect = checkNotNull(syntax.selectedItem as? String)
        require(locationInput.text.isNotBlank()) { "Choose a local parent folder." }
        return ScaffoldProjectSelection(
            catalogue.revision,
            type.id,
            current.id,
            nameInput.text,
            Path.of(locationInput.text).toUri(),
            dialect,
            folderControls.mapValues { it.value.text },
            (profiles.selectedItem as? ScaffoldProfileOption)?.id,
        )
    }
}

private class IntellijScaffoldReview {
    private val destination = JBLabel()
    private val syntax = JBLabel()
    private val status = JBLabel()
    val back = JButton("Back")
    private val create = JButton("Create Project")
    private val open = JButton("Open Project").apply { isVisible = false }
    private var openProject: (() -> Unit)? = null
    private val rows =
        object : DefaultTableModel(arrayOf<Any>("Change", "Path or declaration"), 0) {
            override fun isCellEditable(
                row: Int,
                column: Int,
            ) = false
        }

    fun component(
        returnToDetails: () -> Unit,
        approve: () -> Unit,
    ) = JPanel(BorderLayout()).apply {
        add(
            JPanel(GridLayout(0, 1, 0, LABEL_GAP)).apply {
                add(field("Destination", destination))
                add(field("Syntax", syntax))
            },
            BorderLayout.NORTH,
        )
        add(JBScrollPane(JBTable(rows)), BorderLayout.CENTER)
        add(
            JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEADING)).apply {
                add(back.apply { addActionListener { returnToDetails() } })
                add(create.apply { addActionListener { approve() } })
                add(open.apply { addActionListener { openProject?.invoke() } })
                add(status)
            },
            BorderLayout.SOUTH,
        )
    }

    fun creating() {
        back.isEnabled = false
        create.isEnabled = false
    }

    fun created(
        path: Path,
        openAction: (() -> Unit)?,
    ) {
        back.isEnabled = true
        status.text = "Created $path."
        openProject = openAction
        open.isVisible = openAction != null
    }

    fun show(plan: ScaffoldProjectReview) {
        back.isEnabled = true
        create.isEnabled = true
        status.text = ""
        openProject = null
        open.isVisible = false
        destination.text = Path.of(plan.destination).toString()
        syntax.text = syntaxLabel(plan.selection.dialect)
        rows.rowCount = 0
        plan.directories.forEach { rows.addRow(arrayOf("Folder", it)) }
        plan.files.forEach { rows.addRow(arrayOf("Create", it)) }
        plan.modules.forEach { rows.addRow(arrayOf("Register", it.targetId ?: it.id)) }
    }
}

private fun field(
    name: String,
    control: JComponent,
) = JPanel(BorderLayout(0, JBUI.scale(LABEL_GAP))).apply {
    border = JBUI.Borders.emptyBottom(FIELD_SPACING)
    if (control.accessibleContext.accessibleName.isNullOrEmpty()) control.accessibleContext.accessibleName = name
    add(JBLabel(name).apply { labelFor = control }, BorderLayout.NORTH)
    add(control, BorderLayout.CENTER)
}

private fun syntaxLabel(id: String?) =
    when (id) {
        "kotlin" -> "Kotlin"
        "java" -> "Java"
        else -> ""
    }

private fun <T> DefaultComboBoxModel<T>.replace(
    options: List<T>,
    preferred: T?,
) {
    removeAllElements()
    addAll(options)
    selectedItem = preferred?.takeIf(options::contains) ?: options.firstOrNull()
}

private fun JBTextField.onEdit(action: () -> Unit) {
    document.addDocumentListener(
        object : DocumentListener {
            override fun insertUpdate(event: DocumentEvent) = action()

            override fun removeUpdate(event: DocumentEvent) = action()

            override fun changedUpdate(event: DocumentEvent) = action()
        },
    )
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
