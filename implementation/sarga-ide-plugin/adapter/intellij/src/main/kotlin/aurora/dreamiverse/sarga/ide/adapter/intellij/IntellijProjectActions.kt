package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path

@Service(Service.Level.PROJECT)
internal class IntellijProjectActions(private val project: Project) {
    private val requests get() = project.service<IntellijRequests>()
    private val adapter get() = project.service<IntellijAdapter>()

    suspend fun activeTarget(file: VirtualFile?): TargetRef? {
        val snapshot = snapshot(file)
        return snapshot.active ?: chooseTarget(snapshot)?.ref
    }

    suspend fun importProject(selected: VirtualFile?) {
        val root = selectedDirectory(selected)
        val imported = requests.read { it.openProject(OpenProject(root.toUri())) }
        adapter.projectChanged(ProjectChange(root.toUri(), imported, false))
        val chosen = imported.active ?: chooseTarget(imported)?.ref
        if (chosen != null) requests.read { it.selectTarget(chosen) }
    }

    suspend fun selectTarget(file: VirtualFile?) {
        val chosen = chooseTarget(snapshot(file)) ?: return
        requests.read { it.selectTarget(chosen.ref) }
    }

    suspend fun create(kind: String, location: VirtualFile?) {
        requests.requireTrust()
        val snapshot = snapshot(location)
        val parentModule = if (kind == "submodule") {
            val modules = snapshot.targets.map { it.ref.module }.distinct().filterNot { it == ":" }
            check(modules.isNotEmpty()) { "Select an existing Gradle module before creating a submodule." }
            requests.choose("Parent Gradle Module", modules) { it } ?: return
        } else null
        val name = withContext(Dispatchers.EDT) {
            Messages.showInputDialog(project, "Directory name", "New Sarga ${kind.replaceFirstChar(Char::uppercaseChar)}",
                Messages.getQuestionIcon())
        } ?: return
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*"))) {
            "Use letters, digits, hyphens, or underscores in the directory name."
        }
        val dialect = if (kind == "project") requests.choose("Sarga Project Dialect", SourceDialect.entries) { it.name } ?: return
            else snapshot.dialect
        val starter = if (dialect == SourceDialect.KOTLIN) {
            requests.choose("Sarga Starter", listOf("default", "empty")) { if (it == "default") "SDK starter" else "Empty project" }
                ?: return
        } else "empty"
        val parent = if (kind == "module") snapshot.workspace.root else selectedDirectory(location).toUri()
        val selection = ScaffoldRequest(
            workspace = snapshot.workspace, parent = parent, name = name, kind = kind,
            sdk = snapshot.active?.sdk ?: "sarga", dialect = dialect, starter = starter,
            modules = emptyList(), capabilities = emptySet(), targets = emptyList(),
            wrapper = kind == "project", parentModule = parentModule,
        )
        val plan = requests.read { it.previewProject(selection) }
        val description = plan.changes.joinToString("\n") { change ->
            "${if (change.before == null) "Create" else "Update"} ${Path.of(change.path)}"
        }
        val grant = requests.review(plan.workspace, "project.create", plan.fingerprint, description) ?: return
        val result = Path.of(requests.read { it.createProject(Confirmed(plan, grant)) })
        withContext(Dispatchers.EDT) {
            if (kind == "project") ProjectUtil.openOrImport(result, project, true)
            else VfsUtil.markDirtyAndRefresh(true, true, true, result.parent.toFile())
        }
    }

    suspend fun currentProject(file: VirtualFile?): ProjectSnapshot = snapshot(file, acceptChanged = true)

    private suspend fun snapshot(file: VirtualFile?, acceptChanged: Boolean = false): ProjectSnapshot {
        val known = file?.let(adapter::projectFor)
        if (known != null) {
            check(acceptChanged || !known.needsImport) { "Import the changed Sarga project before selecting a target." }
            known.project?.let { return it }
        }
        val base = checkNotNull(project.basePath) { "Open the project folder first." }
        return requests.read { it.openProject(OpenProject(Path.of(base).toUri())) }
    }

    private fun selectedDirectory(file: VirtualFile?): Path {
        if (file != null && file.isInLocalFileSystem) return (if (file.isDirectory) file else file.parent).toNioPath()
        return Path.of(checkNotNull(project.basePath) { "Open the project folder first." })
    }

    private suspend fun chooseTarget(snapshot: ProjectSnapshot): TargetModel? {
        check(snapshot.targets.isNotEmpty()) { "Import a Sarga project with a declared Gradle target." }
        return requests.choose("Sarga Target", snapshot.targets) { "${it.ref.module} · ${it.ref.target} · ${it.ref.sdk}" }
    }
}

internal abstract class SargaProjectAction : AnAction() {
    final override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project != null
    }

    final override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
        project.service<IntellijRequests>().action { perform(project.service(), file) }
    }

    protected abstract suspend fun perform(actions: IntellijProjectActions, file: VirtualFile?)
}

internal class NewSargaProject : SargaProjectAction() {
    override suspend fun perform(actions: IntellijProjectActions, file: VirtualFile?) = actions.create("project", file)
}
internal class NewSargaModule : SargaProjectAction() {
    override suspend fun perform(actions: IntellijProjectActions, file: VirtualFile?) = actions.create("module", file)
}
internal class NewSargaSubmodule : SargaProjectAction() {
    override suspend fun perform(actions: IntellijProjectActions, file: VirtualFile?) = actions.create("submodule", file)
}
internal class ImportSargaProject : SargaProjectAction() {
    override suspend fun perform(actions: IntellijProjectActions, file: VirtualFile?) = actions.importProject(file)
}
internal class SelectSargaTarget : SargaProjectAction() {
    override suspend fun perform(actions: IntellijProjectActions, file: VirtualFile?) = actions.selectTarget(file)
}
