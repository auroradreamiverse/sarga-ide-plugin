package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Path

@Service(Service.Level.PROJECT)
internal class IntellijProjectActions(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()
    private val adapter get() = project.service<IntellijAdapter>()

    suspend fun activeTarget(file: VirtualFile?): TargetRef? {
        val snapshot = snapshot(file)
        return snapshot.active ?: chooseTarget(snapshot)?.ref
    }

    suspend fun inspect(
        file: VirtualFile?,
        node: IntellijInventoryNode?,
    ) {
        val selected = node?.project ?: snapshot(file, acceptChanged = true)
        IntellijTargetDetails(requests, project.service()).open(selected, node, file)
    }

    suspend fun inspectActionContext(
        anchor: IntellijActionAnchor,
        scope: IntellijActionScope,
        target: TargetRef?,
    ) {
        val workspace = scope.workspace ?: return inspect(anchor.file, anchor.node)
        val snapshot = requests.read { it.currentProject(workspace) }
        val node = IntellijInventoryNode(
            target?.target ?: snapshot.workspace.id,
            snapshot,
            target?.module ?: scope.module,
            target,
        )
        IntellijTargetDetails(requests, project.service()).open(snapshot, node, anchor.file)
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

    suspend fun create(
        kind: String,
        location: VirtualFile?,
        node: IntellijInventoryNode? = null,
    ) {
        requests.requireTrust()
        val newProject = kind == "project"
        val submodule = kind == "submodule"
        val snapshot =
            node?.let { requests.read { remote -> remote.currentProject(it.project.workspace) } }
                ?: snapshot(location, acceptChanged = true)
        val dialect =
            if (newProject) {
                requests.choose("Sarga Project Dialect", SourceDialect.entries) { it.name } ?: return
            } else {
                snapshot.dialect
            }
        val selectedParent =
            if (submodule) {
                owningModule(snapshot, location, node)?.takeUnless { it == ":" }
            } else {
                null
            }
        val parent = if (newProject) creationDirectory(snapshot, location, node) else snapshot.workspace.root
        val sdk = snapshot.active?.sdk ?: "sarga"
        val choices = IntellijScaffoldChoices(requests)
        val chosen =
            choices.starter(ScaffoldStarterQuery(snapshot.workspace, parent, kind, sdk, dialect), selectedParent)
                ?: return
        val parentModule =
            if (submodule) {
                choices.parent(snapshot, chosen.starter, selectedParent) ?: return
            } else {
                null
            }
        val destinationParent = parentModule?.let { moduleDirectory(snapshot, it) } ?: parent
        val name =
            withContext(Dispatchers.EDT) {
                Messages.showInputDialog(
                    project,
                    "Directory name",
                    "New Sarga ${kind.replaceFirstChar(Char::uppercaseChar)}",
                    Messages.getQuestionIcon(),
                )
            } ?: return
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*"))) {
            "Use letters, digits, hyphens, or underscores in the directory name."
        }
        val selection =
            ScaffoldRequest(
                workspace = snapshot.workspace,
                parent = destinationParent,
                name = name,
                kind = kind,
                sdk = sdk,
                dialect = dialect,
                starter = if (chosen.starter == null) "empty" else null,
                modules = emptyList(),
                capabilities = emptySet(),
                targets = emptyList(),
                wrapper = newProject,
                parentModule = parentModule,
                selectedStarter = chosen.starter,
                gameSelection = chosen.gameSelection,
            )
        val plan = requests.read { it.previewProject(selection) }
        val grant = requests.review(plan.workspace, "project.create", plan.fingerprint, choices.detail(plan)) ?: return
        val result = Path.of(requests.read { it.createProject(Confirmed(plan, grant)) })
        check(result.normalize() == Path.of(plan.destination).normalize()) {
            "The SDK reported a different destination from the reviewed scaffold."
        }
        val discoveryIssue = discoverScaffold(selection, plan, result)
        if (discoveryIssue != null && !newProject) adapter.retainProjectAfterDiscoveryFailure(snapshot)
        withContext(Dispatchers.EDT) {
            if (discoveryIssue != null) {
                Messages.showWarningDialog(
                    project,
                    "Created $result. Sarga discovery reported: $discoveryIssue",
                    "Sarga Project Discovery",
                )
            }
            if (newProject) {
                ProjectUtil.openOrImport(result, project, true)
            } else {
                VfsUtil.markDirtyAndRefresh(true, true, true, result.parent.toFile())
            }
        }
    }

    private suspend fun discoverScaffold(
        selection: ScaffoldRequest,
        plan: ScaffoldPlan,
        destination: Path,
    ): String? {
        val root = if (selection.kind == "project") destination.toUri() else selection.workspace.root
        return try {
            val published = requests.read { it.openProject(OpenProject(root)) }
            val errors = published.problems.filter { it.severity.equals("error", ignoreCase = true) }
            if (errors.isNotEmpty()) return errors.joinToString("\n") { "${it.code}: ${it.message}" }
            if (published.dialect != selection.dialect) {
                return "The discovered project has a different Sarga dialect."
            }
            val review = plan.review ?: return null
            if (selection.kind != "project") {
                val module = "${selection.parentModule.orEmpty()}:${selection.name}"
                val location = published.declaredModules[module]?.let(Path::of)?.normalize()
                if (location != destination.normalize()) {
                    return "The current declarations do not register $module at $destination."
                }
            }
            val targets =
                published.targets.mapTo(mutableSetOf()) { (ref) ->
                    "${ref.module.removeSuffix(":")}:${ref.target}"
                }
            val missing = review.registrations.flatMap { it.targetIds }.filterNot(targets::contains)
            if (missing.isEmpty()) null else "The current declarations omit reviewed targets ${missing.joinToString()}."
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure.message ?: "The SDK did not return a discovered project."
        }
    }

    private fun owningModule(
        snapshot: ProjectSnapshot,
        location: VirtualFile?,
        node: IntellijInventoryNode?,
    ): String? {
        if (node != null) return node.module
        val selected = location?.localPathOrNull()?.toAbsolutePath()?.normalize() ?: return null
        return moduleIds(snapshot)
            .map { id -> id to Path.of(moduleDirectory(snapshot, id)) }
            .filter { (_, directory) -> selected.startsWith(directory) }
            .maxByOrNull { (_, directory) -> directory.nameCount }
            ?.first
    }

    private fun creationDirectory(
        snapshot: ProjectSnapshot,
        location: VirtualFile?,
        node: IntellijInventoryNode?,
    ): URI {
        if (node != null) return node.module?.let { moduleDirectory(snapshot, it) } ?: snapshot.workspace.root
        if (location == null) return snapshot.workspace.root
        require(
            location.isDirectory || location.name == "sarga.project.json",
        ) { "Select a folder for the new Sarga project." }
        return selectedDirectory(location).toUri()
    }

    private fun moduleDirectory(
        snapshot: ProjectSnapshot,
        module: String,
    ): URI =
        snapshot.declaredModules[module] ?: run {
            require(module in moduleIds(snapshot)) { "The selected Sarga parent module is no longer available." }
            val relative = module.trimStart(':').replace(':', '/')
            Path.of(snapshot.workspace.root).resolve(relative).toUri()
        }

    private fun moduleIds(snapshot: ProjectSnapshot) =
        snapshot.declaredModules.keys + snapshot.targets.map { it.ref.module }

    suspend fun currentProject(file: VirtualFile?): ProjectSnapshot = snapshot(file, acceptChanged = true)

    private suspend fun snapshot(
        file: VirtualFile?,
        acceptChanged: Boolean = false,
    ): ProjectSnapshot {
        val known = file?.let(adapter::projectFor)
        if (known != null) {
            check(acceptChanged || !known.needsImport) { "Import the changed Sarga project before selecting a target." }
            known.project?.let { return it }
        }
        val base = checkNotNull(project.basePath) { "Open the project folder first." }
        return requests.read { it.openProject(OpenProject(Path.of(base).toUri())) }
    }

    private fun selectedDirectory(file: VirtualFile?): Path {
        val directory = if (file?.isDirectory == true) file else file?.parent
        directory?.localPathOrNull()?.let { return it }
        return Path.of(checkNotNull(project.basePath) { "Open the project folder first." })
    }

    private suspend fun chooseTarget(snapshot: ProjectSnapshot): TargetModel? {
        check(snapshot.targets.isNotEmpty()) { "Import a Sarga project with a declared Gradle target." }
        return requests.choose(
            "Sarga Target",
            snapshot.targets,
        ) { "${it.ref.module} · ${it.ref.target} · ${it.ref.sdk}" }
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
        val node = event.getData(inventoryNodeKey)
        project.service<IntellijRequests>().action { perform(project.service(), file, node) }
    }

    protected abstract suspend fun perform(
        actions: IntellijProjectActions,
        file: VirtualFile?,
        node: IntellijInventoryNode?,
    )
}

internal class NewSargaProject : SargaProjectAction() {
    override suspend fun perform(
        actions: IntellijProjectActions,
        file: VirtualFile?,
        node: IntellijInventoryNode?,
    ) = actions.create("project", file, node)
}

internal class NewSargaModule : SargaProjectAction() {
    override suspend fun perform(
        actions: IntellijProjectActions,
        file: VirtualFile?,
        node: IntellijInventoryNode?,
    ) = actions.create("module", file, node)
}

internal class NewSargaSubmodule : SargaProjectAction() {
    override suspend fun perform(
        actions: IntellijProjectActions,
        file: VirtualFile?,
        node: IntellijInventoryNode?,
    ) = actions.create("submodule", file, node)
}

internal class ImportSargaProject : SargaProjectAction() {
    override suspend fun perform(
        actions: IntellijProjectActions,
        file: VirtualFile?,
        node: IntellijInventoryNode?,
    ) = actions.importProject(file)
}

internal class SelectSargaTarget : SargaProjectAction() {
    override suspend fun perform(
        actions: IntellijProjectActions,
        file: VirtualFile?,
        node: IntellijInventoryNode?,
    ) = actions.selectTarget(file)
}
