package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.VirtualFile
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import java.net.URI
import java.nio.file.Path

internal class SargaModuleFormatAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = selection(event) != null
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val selected = selection(event) ?: return
        val requests = project.service<IntellijRequests>()
        requests.action {
            requests.requireTrust()
            val preview = requests.query<ModuleFormatPreview>(selected, SargaWorkflowServer::formatModules)
            check(preview.workspace == selected.workspace) { STALE_SARGA_EDIT }
            if (preview.files.isEmpty()) {
                requests.inform(preview.issues.joinToString("\n").ifBlank { "Sarga found no formatting changes." })
            } else {
                val review = IntellijEditReview(project, requests, requests.client())
                val changes =
                    preview.files.map { file ->
                        IntellijDocumentEdit(
                            VersionedTextDocumentIdentifier(file.uri.toString(), file.version),
                            file.edits,
                        )
                    }
                val edit = IntellijVersionedEdit(changes, null)
                val plan = review.plan(edit, preview.files.associate { it.uri.toString() to it.digest })
                val label = event.presentation.text.orEmpty()
                if (review.approve(plan, label, preview.issues)) {
                    review.apply(plan, label) { check(selection(event) == selected) { STALE_SARGA_EDIT } }
                }
            }
        }
    }

    private fun selection(event: AnActionEvent): ModuleFormatRequest? {
        val adapter = event.project?.service<IntellijAdapter>()
        val files =
            event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.toList()
                ?: listOfNotNull(event.getData(CommonDataKeys.VIRTUAL_FILE))
        val action = ActionManager.getInstance().getId(this)
        val all = action == "Sarga.FormatAllModules"
        val owners = files.mapNotNull { if (it.isDirectory) adapter?.projectFor(it)?.project else null }
        if (owners.isEmpty() || owners.size != files.size || owners.distinct().size != 1) return null
        val project = owners.first()
        val folders = files.mapNotNull(VirtualFile::localPathOrNull).map(Path::toUri).distinct()
        val root = Path.of(project.workspace.root)
        val selected = folders.singleOrNull()?.let(Path::of)
        val modulePaths =
            project.declaredModules.values
                .map { Path.of(it) }
                .toSet()
        val eligible =
            when (action) {
                "Sarga.FormatAllModules" -> selected == root
                "Sarga.FormatModule" -> selected in modulePaths && selected != root
                "Sarga.FormatSelectedModules" -> folders.size > 1 && folders.all { Path.of(it) in modulePaths }
                else -> false
            }
        return ModuleFormatRequest(project.workspace, folders, all).takeIf { eligible }
    }
}

private data class ModuleFormatRequest(
    val workspace: WorkspaceRef,
    val folders: List<URI>,
    val all: Boolean,
)

private data class ModuleFormatFile(
    val uri: URI,
    val version: Int?,
    val digest: String,
    val edits: List<TextEdit>,
)

private data class ModuleFormatPreview(
    val workspace: WorkspaceRef,
    val files: List<ModuleFormatFile>,
    val issues: List<String>,
)
