package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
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
        val selected = node?.project ?: snapshot(file)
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

    suspend fun currentProject(file: VirtualFile?): ProjectSnapshot = snapshot(file)

    private suspend fun snapshot(file: VirtualFile?): ProjectSnapshot {
        file?.let(adapter::projectFor)?.project?.let { return it }
        val base = checkNotNull(project.basePath) { "Open the project folder first." }
        return requests.read { it.openProject(OpenProject(Path.of(base).toUri())) }
    }

    private suspend fun chooseTarget(snapshot: ProjectSnapshot): TargetModel? {
        check(snapshot.targets.isNotEmpty()) { "Open a Sarga project with declared targets." }
        return requests.choose(
            "Sarga Target",
            snapshot.targets,
        ) { "${it.ref.module} · ${it.ref.target} · ${it.ref.sdk}" }
    }
}
