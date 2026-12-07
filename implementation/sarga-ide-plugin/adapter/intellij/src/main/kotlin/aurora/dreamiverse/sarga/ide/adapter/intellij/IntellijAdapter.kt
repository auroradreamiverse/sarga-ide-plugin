package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspClientManagerListener
import com.intellij.platform.lsp.api.LspServerState
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.WorkspaceFoldersChangeEvent
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.PROJECT)
internal class IntellijAdapter(
    private val project: Project,
) : Disposable {
    private val projects = ConcurrentHashMap<Path, ProjectChange>()
    private var observing = false
    private var roots = emptySet<Path>()
    private val removedRoots = mutableSetOf<Path>()
    private var notifiedClient: LspClient? = null
    private var notifiedRoots = emptySet<Path>()

    fun descriptor() = SargaLspClientDescriptor(project, projectRoots())

    fun snapshots(): List<ProjectSnapshot> =
        projects.values.mapNotNull(ProjectChange::project).sortedBy { it.workspace.root.toString() }

    fun presentationSnapshots(): List<PresentationWorkspaceSnapshot> =
        projects.values.mapNotNull { it.presentation ?: it.project?.presentation }.sortedBy { it.workspace.root.toString() }

    fun observeProjectRoots() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || observing) return@invokeLater
            observing = true
            project.messageBus.connect(this).subscribe(
                ModuleRootListener.TOPIC,
                object : ModuleRootListener {
                    override fun rootsChanged(event: ModuleRootEvent) = refreshProjectRoots()
                },
            )
            LspClientManager.getInstance(project).addListener(
                object : LspClientManagerListener {
                    override fun serverStateChanged(lspClient: LspClient) {
                        if (lspClient.providerClass == IntellijSourceFeatures::class.java &&
                            lspClient.state == LspServerState.Running
                        ) {
                            refreshProjectRoots()
                        }
                    }
                },
                this,
                false,
            )
            applyProjectRoots()
        }
    }

    private fun refreshProjectRoots() {
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed && observing) applyProjectRoots()
        }
    }

    private fun applyProjectRoots() {
        val current = projectRoots()
        val removed = roots - current
        roots = current
        removedRoots.addAll(removed)
        removedRoots.removeAll { path -> current.any(path::startsWith) }
        for (root in projects.keys) {
            if (removed.any(root::startsWith) && current.none(root::startsWith)) {
                val stale = projects.remove(root) ?: continue
                if (stale.project != null) refreshHighlighting(root)
                project.messageBus.syncPublisher(IntellijInventoryListener.TOPIC).projectChanged(stale.root)
            }
        }

        val manager = LspClientManager.getInstance(project)
        val provider = IntellijSourceFeatures::class.java
        val clients = manager.getClients(provider)
        val running = clients.firstOrNull { it.state == LspServerState.Running }
        if (running == null) {
            if (current.isNotEmpty() && clients.none { it.state == LspServerState.Initializing }) {
                manager.ensureClientStarted(provider, SargaLspClientDescriptor(project, current))
            }
            return
        }
        val before =
            if (running ===
                notifiedClient
            ) {
                notifiedRoots
            } else {
                (running.descriptor as SargaLspClientDescriptor).workspaceRoots
            }
        notifiedClient = running
        notifiedRoots = current
        if (before == current) return
        val event =
            WorkspaceFoldersChangeEvent(
                (current - before).map(::workspaceFolder),
                (before - current).map(::workspaceFolder),
            )
        running.sendNotification {
            it.workspaceService.didChangeWorkspaceFolders(
                DidChangeWorkspaceFoldersParams(event),
            )
        }
    }

    private fun projectRoots(): Set<Path> =
        runReadActionBlocking {
            val contentRoots = ProjectRootManager.getInstance(project).contentRoots.toList()
            val base = project.basePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }
            (contentRoots + listOfNotNull(base)).mapNotNullTo(linkedSetOf()) { file ->
                file.takeIf { it.isValid && it.isDirectory }?.normalizedProjectPath()
            }
        }

    fun projectFor(file: VirtualFile): ProjectChange? {
        val normalized = file.normalizedProjectPath() ?: return null
        return projects.entries
            .filter { normalized.startsWith(it.key) }
            .maxByOrNull { it.key.nameCount }
            ?.value
    }

    fun dialect(file: VirtualFile): SourceDialect? = projectFor(file)?.project?.dialect

    fun projectChanged(
        change: ProjectChange,
        fromLanguageServer: Boolean = false,
    ) {
        val path = runCatching { Path.of(change.root).toAbsolutePath().normalize() }.getOrNull() ?: return
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            if (fromLanguageServer && closedRoot(path)) return@invokeLater
            updateProject(path, change)
        }
    }

    fun retainProjectAfterDiscoveryFailure(previous: ProjectSnapshot) {
        val root = previous.workspace.root
        val path = Path.of(root).toAbsolutePath().normalize()
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || closedRoot(path)) return@invokeLater
            val current = projects[path]?.project
            if (current != null &&
                current.problems.none { it.severity.equals("error", ignoreCase = true) }
            ) {
                return@invokeLater
            }
            updateProject(path, ProjectChange(root, previous, true))
        }
    }

    private fun closedRoot(path: Path) = removedRoots.any(path::startsWith) && roots.none(path::startsWith)

    private fun updateProject(
        path: Path,
        change: ProjectChange,
    ) {
        val previous = if (change.project == null && change.presentation == null) projects.remove(path) else projects.put(path, change)
        if (previous?.project?.dialect != change.project?.dialect) refreshHighlighting(path)
        if (previous?.project != change.project || previous?.presentation != change.presentation) {
            project.messageBus.syncPublisher(IntellijInventoryListener.TOPIC).projectChanged(change.root)
        }
    }

    private fun refreshHighlighting(root: Path) {
        for (editor in EditorFactory.getInstance().allEditors.filterIsInstance<EditorEx>()) {
            if (editor.project != project) continue
            val file = FileDocumentManager.getInstance().getFile(editor.document) ?: continue
            if (file.fileType != SargaFileType) continue
            val path = file.normalizedProjectPath() ?: continue
            if (path.startsWith(root)) {
                editor.highlighter =
                    EditorHighlighterFactory
                        .getInstance()
                        .createEditorHighlighter(file, editor.colorsScheme, project)
            }
        }
    }

    override fun dispose() {
        projects.clear()
        notifiedClient = null
    }
}

internal fun workspaceFolder(path: Path) =
    WorkspaceFolder(
        path.toUri().toString(),
        path.fileName?.toString() ?: path.toString(),
    )

private fun VirtualFile.normalizedProjectPath(): Path? =
    (canonicalFile ?: this).localPathOrNull()?.toAbsolutePath()?.normalize()

internal fun VirtualFile.localPathOrNull(): Path? {
    if (!isInLocalFileSystem) return null
    return try {
        toNioPath()
    } catch (_: UnsupportedOperationException) {
        null
    }
}
