package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersionDraft
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersionEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectToolVersions
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

/** A typed tool-version form within the native Settings editor. */
internal class IntellijToolSettings(
    private val project: Project,
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
    private val current: () -> WorkspaceRef?,
    private val refresh: () -> Unit,
) {
    fun panel(
        workspace: WorkspaceRef,
        versions: ProjectToolVersions,
    ): JPanel {
        val editable = versions.owner == "authored"
        val editor = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
        val fields = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
        val status = JBLabel(versions.reason ?: if (versions.tools.isEmpty()) "No tools configured." else "")
        val choices = versions.tools.map(ProjectToolVersion::toolId) + if (editable) listOf("Add Tool") else emptyList()
        val selector = ComboBox(choices.toTypedArray())
        selector.accessibleContext.accessibleName = "Tool"
        if (choices.isNotEmpty()) {
            editor.add(selector)
            editor.add(fields)
        }
        selector.addActionListener {
            fields.removeAll()
            addFields(fields, workspace, versions, versions.tools.getOrNull(selector.selectedIndex), status)
            fields.revalidate()
            fields.repaint()
        }
        if (choices.isNotEmpty()) addFields(fields, workspace, versions, versions.tools.firstOrNull(), status)
        editor.add(
            JBLabel(
                if (versions.owner == "gradle") {
                    "Published Gradle settings. Edit the owning Gradle source."
                } else {
                    "Sarga selects the exact installed version during Run."
                },
            ),
        )
        versions.source?.let { source ->
            editor.add(JBLabel("Source · " + Path.of(source).fileName))
            editor.add(
                JButton("Open Source").apply { addActionListener { requests.action { views.source(source, null) } } },
            )
        }
        editor.add(status)
        return editor
    }

    private fun addFields(
        panel: JPanel,
        workspace: WorkspaceRef,
        versions: ProjectToolVersions,
        tool: ProjectToolVersion?,
        status: JBLabel,
    ) {
        val editable = versions.owner == "authored"
        val id = textField(panel, "Tool ID", tool?.toolId.orEmpty(), editable && tool == null)
        val minimum = textField(panel, "Minimum version", tool?.minVersion.orEmpty(), editable)
        val maximum = textField(panel, "Maximum version", tool?.maxVersion.orEmpty(), editable)
        val path = textField(panel, "Path", tool?.executablePath ?: tool?.installationPath.orEmpty(), editable)
        val kind = ComboBox(arrayOf("Use Setup registrations", "Executable path", "Installation directory"))
        kind.accessibleContext.accessibleName = "Host path"
        kind.selectedIndex =
            when {
                tool?.executablePath != null -> 1
                tool?.installationPath != null -> 2
                else -> 0
            }
        kind.isEnabled = editable
        panel.add(kind)
        if (!editable) return
        val review = JButton("Review")
        review.addActionListener {
            val value = path.text.trim()
            if (kind.selectedIndex != 0 && value.isEmpty()) {
                status.text = "Enter the selected host path or use Setup registrations."
                return@addActionListener
            }
            val change =
                ProjectToolVersion(
                    id.text.trim(),
                    minimum.text.trim(),
                    maximum.text.trim(),
                    value.takeIf { kind.selectedIndex == 1 },
                    value.takeIf { kind.selectedIndex == 2 },
                )
            val draft = ProjectToolVersionDraft(workspace, checkNotNull(versions.revision), change)
            review.isEnabled = false
            requests.action {
                try {
                    review(draft, checkNotNull(versions.source))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: IllegalStateException) {
                    withContext(Dispatchers.EDT) { status.text = failure.message }
                } catch (failure: IllegalArgumentException) {
                    withContext(Dispatchers.EDT) { status.text = failure.message }
                } finally {
                    withContext(Dispatchers.EDT) { review.isEnabled = true }
                }
            }
        }
        panel.add(review)
    }

    private suspend fun review(
        draft: ProjectToolVersionDraft,
        source: URI,
    ) {
        requests.requireTrust()
        val proposed = requests.read { it.previewToolVersion(draft) }
        val approved =
            withContext(Dispatchers.EDT) {
                checkSelection(draft, proposed, source)
                val summary =
                    listOf(
                        source.path,
                        describe(proposed.before),
                        describe(proposed.after),
                    ).joinToString("\n\n")
                Messages.showYesNoDialog(project, summary, "Apply Sarga Tool Settings", Messages.getQuestionIcon()) ==
                    Messages.YES
            }
        if (!approved) return
        val currentReview = requests.read { it.previewToolVersion(draft) }
        check(currentReview == proposed) { "The tool declaration changed. Review it again." }
        withContext(Dispatchers.EDT) {
            checkSelection(draft, proposed, source)
            requests.requireTrust()
            save(proposed)
            refresh()
        }
    }

    private fun checkSelection(
        draft: ProjectToolVersionDraft,
        edit: ProjectToolVersionEdit,
        source: URI,
    ) {
        check(
            current() == draft.workspace && edit.workspace == draft.workspace && edit.source == source &&
                edit.revision == draft.revision,
        ) {
            "The selected project or tool declaration changed. Review it again."
        }
    }

    private fun save(edit: ProjectToolVersionEdit) {
        val path = Path.of(edit.source)
        check(path.toRealPath() == path) { "The authored declaration path changed. Review it again." }
        val file = checkNotNull(VfsUtil.findFile(path, true)) { "The authored run declaration is unavailable." }
        val documents = FileDocumentManager.getInstance()
        val document = checkNotNull(documents.getDocument(file)) { "The authored run declaration cannot be opened." }
        WriteCommandAction.writeCommandAction(project).withName("Sarga Tool Settings").run<RuntimeException> {
            val bytes = Files.readAllBytes(path)
            val fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            val source = bytes.decodeToString()
            check(
                fingerprint == edit.revision && !documents.isDocumentUnsaved(document) && document.isWritable &&
                    edit.start in 0..source.length && edit.end in edit.start..source.length,
            ) {
                "Save or close modified source and review the current declaration again."
            }
            val start = source.substring(0, edit.start).replace("\r\n", "\n").length
            val end = source.substring(0, edit.end).replace("\r\n", "\n").length
            check(document.text == source.replace("\r\n", "\n")) { "The declaration text changed. Review it again." }
            document.replaceString(start, end, edit.replacement)
        }
        documents.saveDocument(document)
        check(!documents.isDocumentUnsaved(document)) { "The editor could not save the reviewed tool settings." }
    }

    private fun textField(
        panel: JPanel,
        name: String,
        value: String,
        editable: Boolean,
    ): JBTextField =
        JBTextField(value, INPUT_COLUMNS).also { field ->
            field.isEditable = editable
            field.accessibleContext.accessibleName = name
            panel.add(JBLabel(name).apply { labelFor = field })
            panel.add(field)
        }

    private fun describe(tool: ProjectToolVersion?): String =
        tool?.let {
            "${it.toolId} · ${it.minVersion} to ${it.maxVersion}\n" +
                (it.executablePath ?: it.installationPath ?: "Use Setup registrations")
        } ?: "No previous requirement."

    private companion object {
        const val INPUT_COLUMNS = 30
    }
}
