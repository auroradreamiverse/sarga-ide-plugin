package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal val inventoryNodeKey = DataKey.create<IntellijInventoryNode>("sarga.inventoryNode")

internal class InspectSargaTarget : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project != null
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val node = event.getData(inventoryNodeKey)
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
        project.service<IntellijRequests>().action { project.service<IntellijProjectActions>().inspect(file, node) }
    }
}

internal class IntellijTargetDetails(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    suspend fun open(
        project: ProjectSnapshot,
        node: IntellijInventoryNode?,
        file: VirtualFile?,
    ) {
        val current = requests.read { it.currentProject(project.workspace) }
        val module = node?.module ?: node?.target?.module ?: if (node == null) owningModule(current, file) else null
        if (module != null && module !in current.declaredModules && current.targets.none { it.ref.module == module }) {
            error("The selected Sarga module is no longer available.")
        }
        val selected = node?.target
        val targets =
            current.targets.filter { target ->
                (module == null || target.ref.module == module) &&
                    (selected == null || target.ref.target == selected.target)
            }
        check(selected == null || targets.isNotEmpty()) { "The selected Sarga target is no longer available." }
        val source = declaration(current.workspace.root)
        val title =
            selected?.let { "Sarga target · ${it.target}" } ?: "Sarga targets · ${module ?: current.workspace.id}"
        views.show(title, report(current, targets, source))
        val options =
            listOfNotNull(source?.let { DetailLink("Project declaration", it) }) +
                targets.flatMap { target ->
                    target.dependencies.flatMap { dependency ->
                        listOfNotNull(
                            dependency.sources?.let { DetailLink("${dependency.coordinate} · Attached source", it) },
                            dependency.binary?.let {
                                DetailLink(
                                    "${dependency.coordinate} · Compiled reference",
                                    artefact = it.copy(target = target.ref),
                                )
                            },
                        )
                    }
                }
        if (options.isEmpty()) return
        val picked = requests.choose("Open Sarga Target Evidence", options, DetailLink::title) ?: return
        if (picked.uri != null) {
            views.openDependencySource(picked.uri)
        } else {
            val saved = requests.query<ArtefactView>(checkNotNull(picked.artefact), SargaWorkflowServer::artefact)
            views.show(
                picked.title,
                IntellijEvidenceViews.describe(saved.ref, saved.metadata, saved.diagnostics) +
                    "\n" + (saved.representation ?: "The SDK did not return a readable archive view."),
            )
        }
    }

    private fun owningModule(
        project: ProjectSnapshot,
        file: VirtualFile?,
    ): String? {
        val path = file?.localPathOrNull()?.toAbsolutePath()?.normalize() ?: return null
        if (path == Path.of(project.workspace.root)) return null
        return project.declaredModules.entries
            .filter { (_, location) -> location.scheme == "file" && path.startsWith(Path.of(location)) }
            .maxByOrNull { (_, location) -> Path.of(location).nameCount }
            ?.key
    }

    private suspend fun declaration(root: URI) =
        withContext(Dispatchers.IO) {
            Path
                .of(root)
                .resolve("sarga.project.json")
                .takeIf(Files::isRegularFile)
                ?.toUri()
        }

    private fun report(
        project: ProjectSnapshot,
        targets: List<TargetModel>,
        source: URI?,
    ) = buildString {
        appendLine(project.workspace.root)
        appendLine("Dialect · ${project.dialect.id}")
        source?.let { appendLine("Project declaration · $it") }
        appendLine()
        appendLine("Modules")
        project.declaredModules.forEach { (id, root) -> appendLine("$id · $root") }
        targets.forEach { appendTarget(it) }
        if (targets.isEmpty()) appendLine("No targets are declared for this selection.")
        project.problems.distinct().forEach { appendDiagnostic(it) }
    }

    private fun StringBuilder.appendTarget(target: TargetModel) {
        val ref = target.ref
        appendLine()
        appendLine("${ref.module} · ${ref.target}")
        appendLine("SDK · ${ref.sdk} · ${target.capabilities.revision}")
        val toolchains =
            target.buildActions.map {
                "${it.toolchain} · ${it.profile} · ${it.platform} · ${it.architecture}"
            }
        appendLine(
            "Tool profiles · ${(target.profileIds + toolchains).distinct().joinToString().ifBlank { "None reported" }}",
        )
        appendLine(
            "Available capabilities · ${target.capabilities.available.joinToString().ifBlank { "None reported" }}",
        )
        target.sources.forEach { appendLine("Source root · $it") }
        target.dependencies.forEach { dependency ->
            val kind = if (dependency.kind == "jvmModule") "JVM dependency" else "Sarga library"
            appendLine(listOfNotNull(kind, dependency.coordinate, dependency.scope).joinToString(" · "))
            dependency.sources?.let { appendLine("  Attached source · $it") }
            dependency.binary?.let { appendLine("  Compiled reference · ${it.format} · ${it.identity}") }
        }
        (target.buildActionDiagnostics + target.capabilities.unavailable.values).distinct().forEach {
            appendDiagnostic(
                it,
            )
        }
    }

    private fun StringBuilder.appendDiagnostic(item: Diagnostic) {
        appendLine("${item.severity} · ${item.code} · ${item.message}")
    }

    private data class DetailLink(
        val title: String,
        val uri: URI? = null,
        val artefact: ArtefactRef? = null,
    )
}
