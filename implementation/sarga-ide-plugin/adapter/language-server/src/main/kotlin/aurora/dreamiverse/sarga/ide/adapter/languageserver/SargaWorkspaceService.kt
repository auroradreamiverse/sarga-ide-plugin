package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.services.WorkspaceService
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

@Suppress("TooManyFunctions") // Owns workspace notification handling and target resolution.
internal class SargaWorkspaceService(
    private val projects: ProjectClientApi,
    private val changed: (ProjectChange) -> Unit,
) : WorkspaceService,
    AutoCloseable {
    private val roots = linkedSetOf<URI>()
    private val aliases = mutableMapOf<Path, Path>()
    private val snapshots = mutableMapOf<URI, ProjectSnapshot>()
    private val changedGraphs = mutableSetOf<URI>()

    @Synchronized
    fun open(root: URI): Result<ProjectSnapshot> {
        val location =
            localPath(root)?.let { path ->
                runCatching { path to path.toRealPath() }.getOrNull()
            } ?: return workspaceFailure("workspace.root", "Choose an existing local project folder.")
        val (path, canonical) = location
        val directory = canonical.toUri()
        if (path != canonical) aliases[path] = canonical
        roots.add(directory)
        val result = projects.open(directory)
        when (result) {
            is Result.Success -> {
                val project = result.value
                val previous = snapshots.put(directory, project)
                if (previous?.workspace != project.workspace) changedGraphs.remove(directory)
                if (previous != project) changed(ProjectChange(directory, project, project.problems, directory in changedGraphs))
            }
            is Result.Failure -> {
                snapshots.remove(directory)?.let { projects.close(it.workspace) }
                changed(ProjectChange(directory, null, result.diagnostics))
            }
        }
        return result
    }

    @Synchronized
    fun current(workspace: WorkspaceRef): Result<ProjectSnapshot> =
        if (snapshots[workspace.root]?.workspace == workspace) projects.current(workspace)
        else workspaceFailure("workspace.revision", "Select the current workspace revision.")

    @Synchronized
    fun requireTarget(ref: TargetRef): Result<TargetModel> {
        if (ref.workspace.root in changedGraphs) {
            return workspaceFailure("workspace.graph-changed", "Import the changed project before using its targets.")
        }
        val current = current(ref.workspace)
        if (current is Result.Failure) return current
        val found = (current as Result.Success).value.targets.firstOrNull { it.ref == ref }
        return found?.let { Result.success(it) }
            ?: workspaceFailure("workspace.target", "Select a target from the current project snapshot.")
    }

    @Synchronized
    fun sourceUri(uri: URI): URI {
        val path = localPath(uri) ?: return uri
        val alias = aliases.keys.filter(path::startsWith).maxByOrNull(Path::getNameCount)
        // Resolve only the declared workspace root so the SDK still checks links inside it.
        return alias?.let {
            val selected = aliases.getValue(it)
            if (runCatching { it.toRealPath() }.getOrNull() == selected) {
                selected.resolve(it.relativize(path)).toUri()
            } else {
                uri
            }
        } ?: uri
    }

    @Synchronized
    fun targetFor(uri: URI): TargetModel? {
        val source = sourceUri(uri)
        val file = localPath(source) ?: return null
        val directory =
            roots
                .mapNotNull { root -> localPath(root)?.let { root to it } }
                .filter { (_, path) -> file.startsWith(path) }
                .maxByOrNull { (_, path) -> path.nameCount }
                ?.first ?: return null
        val cached = snapshots[directory] ?: return null
        if (directory in changedGraphs) return null
        val targets = projects.forSource(cached.workspace, source) as? Result.Success ?: return null
        return targets.value.firstOrNull { it.ref == cached.active } ?: targets.value.singleOrNull()
    }

    @Synchronized
    fun select(ref: TargetRef): Result<TargetModel> {
        val checked = requireTarget(ref)
        if (checked is Result.Failure) return checked
        val selected = projects.select(ref)
        if (selected is Result.Success) {
            (projects.current(ref.workspace) as? Result.Success)?.value?.let(::accept)
        }
        return selected
    }

    @Synchronized
    fun accept(project: ProjectSnapshot) {
        val workspace = project.workspace
        val previous = snapshots[workspace.root]?.workspace ?: return
        if (workspace.id == previous.id && workspace.revision >= previous.revision) {
            if (workspace.revision > previous.revision) changedGraphs.remove(workspace.root)
            snapshots[workspace.root] = project
            changed(ProjectChange(workspace.root, project, project.problems, workspace.root in changedGraphs))
        }
    }

    @Synchronized
    fun requires(capability: String): Boolean = snapshots.values.any { snapshot ->
        snapshot.workspace.root !in changedGraphs && snapshot.targets.any { capability in it.capabilities.available }
    }

    @Synchronized
    override fun didChangeConfiguration(params: DidChangeConfigurationParams) {
        roots.toList().forEach(::open)
    }

    @Synchronized
    override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {
        val watched = params.changes.mapNotNull { event -> uri(event.uri)?.let(::workspacePath) }
        for (root in roots.toList()) {
            val directory = localPath(root) ?: continue
            if (directory.resolve("gradle.properties") in watched) open(root)
            if (watched.any { it.startsWith(directory) && it.fileName.toString() in graphInputs }) {
                val project = snapshots[root] ?: continue
                if (project.targets.isNotEmpty()) changedGraphs.add(root)
                changed(ProjectChange(root, project, project.problems, true))
            }
        }
    }

    override fun didChangeWorkspaceFolders(params: DidChangeWorkspaceFoldersParams) {
        params.event.removed.mapNotNull { uri(it.uri) }.forEach(::remove)
        params.event.added.mapNotNull { uri(it.uri) }.forEach(::open)
    }

    @Synchronized
    fun remove(root: URI) {
        val path = localPath(root) ?: return
        val opened = aliases[path] ?: runCatching { path.toRealPath() }.getOrDefault(path)
        val directory = roots.firstOrNull { localPath(it) == opened } ?: root
        roots.remove(directory)
        aliases.values.removeAll { it == opened }
        changedGraphs.remove(directory)
        snapshots.remove(directory)?.let { projects.close(it.workspace) }
        changed(ProjectChange(directory, null, emptyList()))
    }

    @Synchronized
    override fun close() {
        snapshots.values.forEach { projects.close(it.workspace) }
        snapshots.clear()
        roots.clear()
        aliases.clear()
        changedGraphs.clear()
    }

    private companion object {
        val graphInputs = setOf("gradle.properties", "build.gradle", "build.gradle.kts", "settings.gradle",
            "settings.gradle.kts", "sarga.project.json")
    }
}

internal data class ProjectChange(
    val root: URI,
    val project: ProjectSnapshot?,
    val diagnostics: List<Diagnostic>,
    val needsImport: Boolean = false,
)

internal fun uri(value: String?): URI? = value?.let { runCatching { URI.create(it) }.getOrNull() }

internal fun localPath(uri: URI): Path? =
    if (uri.scheme == "file") runCatching { Path.of(uri).normalize() }.getOrNull() else null

internal fun workspacePath(uri: URI): Path? =
    localPath(uri)?.let { path ->
        runCatching {
            val existing = generateSequence(path, Path::getParent).first(Files::exists)
            existing.toRealPath().resolve(existing.relativize(path))
        }.getOrDefault(path)
    }

internal fun workspaceFailure(
    code: String,
    message: String,
) = Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
