package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

internal suspend fun openGameBuildView(
    project: Project,
    target: TargetRef,
    label: String,
    entry: String?,
) {
    val requests = project.service<IntellijRequests>()
    val choices = IntellijBuildChoices(requests)

    suspend fun catalogue() =
        choices.catalogue(target, null).filter { entry == null || entry in it.native?.entryIds.orEmpty() }
    val offered = catalogue()
    val scopeLabel = if (entry == null) label else "$label › $entry"
    withContext(Dispatchers.EDT) {
        val form =
            IntellijGameBuildView(
                requests,
                scopeLabel,
                offered,
                ::catalogue,
            ) { action ->
                val request = choices.review(target, action, null) ?: return@IntellijGameBuildView null
                val diagnostics = requests.read { it.validateBuild(request) }
                check(
                    diagnostics.none { it.severity == "error" },
                ) { diagnostics.joinToString("\n") { it.description() } }
                project.service<IntellijRunDebugViews>().buildOutput(request, showConsole = false)
            }
        FileEditorManager.getInstance(project).openFile(SargaEditorFile("Sarga Run", JBScrollPane(form), form), true)
    }
}

private class IntellijGameBuildView(
    private val requests: IntellijRequests,
    private val label: String,
    offered: List<BuildAction>,
    private val refresh: suspend () -> List<BuildAction>,
    private val build: suspend (BuildAction) -> BuildOutput?,
) : JPanel(BorderLayout()),
    Disposable {
    private var actions = offered
    private var selected = offered.firstOrNull()
    private var job: Job? = null
    private var message = ""
    private var completed: BuildOutput? = null
    private val form = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val submit = JButton("Build", AllIcons.Actions.BuildLoadChanges)

    init {
        border = JBUI.Borders.empty(CONTENT_PADDING)
        val heading =
            JPanel(BorderLayout()).apply {
                add(JBLabel("$label  ›  Build"), BorderLayout.WEST)
                add(submit, BorderLayout.EAST)
                border = JBUI.Borders.emptyBottom(SECTION_SPACING)
            }
        add(heading, BorderLayout.NORTH)
        add(form, BorderLayout.CENTER)
        submit.addActionListener { selected?.let(::start) }
        render()
    }

    override fun dispose() {
        job?.cancel()
    }

    private fun render(running: Boolean = false) {
        form.removeAll()
        val action = selected
        submit.isEnabled = action != null && action.prerequisites.isEmpty() && !running
        submit.text = if (running) "Building…" else "Build"
        if (action == null) {
            form.add(JBLabel(message.ifEmpty { "No build action is available for this target." }))
        } else {
            form.add(
                JPanel(GridLayout(0, FORM_COLUMNS, FIELD_SPACING, ROW_SPACING)).apply {
                    fields.forEachIndexed { index, field -> add(control(action, index, field, running)) }
                    add(moduleField("Cache", JBLabel(WARM_BUILD_CACHE)))
                },
            )
            form.add(
                JPanel(GridLayout(1, 0, FIELD_SPACING, ROW_SPACING)).apply {
                    add(detail("Toolchain", toolchain(action)))
                    add(detail("Expected output", output(action)))
                },
            )
            form.add(JBLabel("Cold is unavailable for SDK-managed builds."))
            val problems = action.prerequisites.map { it.message } + message
            if (problems.any(String::isNotBlank)) form.add(text(problems.filter(String::isNotBlank).joinToString("\n")))
            completed?.let { form.add(detail("Run Results", resolved(it))) }
        }
        form.revalidate()
        form.repaint()
    }

    private fun control(
        action: BuildAction,
        index: Int,
        field: Field,
        running: Boolean,
    ): JComponent {
        val choices =
            actions
                .filter { candidate ->
                    fields.take(index).all { it.value(candidate) == it.value(action) }
                }.associateByFirst(field.value)
        val menu =
            ComboBox(choices.keys.toTypedArray()).apply {
                selectedItem = field.value(action)
                isEnabled = !running
                addActionListener {
                    selected = choices[selectedItem]
                    completed = null
                    message = ""
                    render()
                }
            }
        return moduleField(field.label, menu)
    }

    private fun start(action: BuildAction) {
        if (job?.isActive == true || action.prerequisites.isNotEmpty()) return
        completed = null
        message = ""
        render(running = true)
        job =
            requests.launchOperation {
                try {
                    val result = build(action)
                    withContext(Dispatchers.EDT) { completed = result }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (problem: IllegalStateException) {
                    handleFailure(action, problem)
                } finally {
                    withContext(Dispatchers.EDT) { render() }
                }
            }
    }

    private suspend fun handleFailure(
        action: BuildAction,
        problem: IllegalStateException,
    ) {
        val diagnostic = problem.message ?: "Sarga could not build this selection."
        val newer = if (STALE.containsMatchIn(diagnostic)) runCatching { refresh() } else null
        withContext(Dispatchers.EDT) {
            message = diagnostic
            newer
                ?.onSuccess { refreshed ->
                    actions = refreshed
                    selected = actions.firstOrNull { choice -> fields.all { it.value(choice) == it.value(action) } }
                        ?: actions.firstOrNull()
                    message += "\nReview the current SDK selection before building."
                }?.onFailure { message += "\n${it.message.orEmpty()}" }
        }
    }

    private fun detail(
        title: String,
        description: String,
    ) = JPanel(BorderLayout(0, ROW_SPACING)).apply {
        border = JBUI.Borders.empty(SECTION_SPACING, 0)
        add(JBLabel(title), BorderLayout.NORTH)
        add(text(description), BorderLayout.CENTER)
    }

    private fun text(description: String) =
        JBTextArea(description).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
        }

    private fun toolchain(action: BuildAction): String =
        listOf(
            "Engine · ${action.native?.engineBaseline ?: action.toolchain}",
            "Profile · ${action.profile}",
            if ("sign" in action.stages) "Signing · SDK prerequisites below" else "No sign stage declared",
        ).joinToString("\n")

    private fun output(action: BuildAction): String =
        listOf(
            if (isPackage(action)) "Package format · verified on the receipt" else "SDK build output",
            "Inputs · ${action.native?.inputIds.orEmpty().joinToString().ifEmpty { "No input receipts required" }}",
            "Revision · ${action.inputRevision}",
        ).joinToString("\n")

    private fun resolved(output: BuildOutput): String =
        output.produced.joinToString("\n") { ref ->
            val primary = if (ref == output.primary) "Primary · " else ""
            "$primary${ref.format} · ${ref.receiptId ?: ref.identity} · ${ref.uri}"
        }

    private data class Field(
        val label: String,
        val value: (BuildAction) -> String,
    )

    private companion object {
        const val CONTENT_PADDING = 16
        const val SECTION_SPACING = 12
        const val FIELD_SPACING = 10
        const val ROW_SPACING = 4
        const val FORM_COLUMNS = 3
        val STALE = Regex("sdk\\.build-selection-stale|[A-Z_]*BUILD[A-Z_]*STALE")
        val fields =
            listOf(
                Field("Action") { "${if (isPackage(it)) "Package" else "Build"} · ${it.id}" },
                Field("Platform", BuildAction::platform),
                Field("Role") { it.roles.joinToString() },
                Field("Architecture", BuildAction::architecture),
                Field("Variant", BuildAction::variant),
                Field("Profile", BuildAction::profile),
                Field("Toolchain", BuildAction::toolchain),
            )

        fun isPackage(action: BuildAction): Boolean = action.stages.any(setOf("package", "sign")::contains)
    }
}

private fun List<BuildAction>.associateByFirst(key: (BuildAction) -> String): Map<String, BuildAction> =
    buildMap { this@associateByFirst.forEach { action -> putIfAbsent(key(action), action) } }
