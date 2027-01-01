package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceInventoryChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceInventorySection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceWatchedInputs
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.WorkspaceService
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

@Suppress("TooManyFunctions") // Owns workspace notification handling and target resolution.
internal class SargaWorkspaceService(
    private val projects: ProjectClientApi,
    private val executor: Executor,
    private val changed: (ProjectChange) -> Unit,
    private val searchSymbols: ((WorkspaceSymbolParams) -> CompletableFuture<WorkspaceSymbols>)? = null,
    private val inventoryChanged: (WorkspaceInventoryChange) -> Unit = {},
) : WorkspaceService,
    AutoCloseable {
    constructor(projects: ProjectClientApi, changed: (ProjectChange) -> Unit) : this(projects, Runnable::run, changed)

    private val nativeReads = Any()
    private val roots = linkedSetOf<URI>()
    private val folders = linkedMapOf<Path, Path>()
    private val aliases = mutableMapOf<Path, Path>()
    private val snapshots = mutableMapOf<URI, ProjectSnapshot>()
    private val presentations = mutableMapOf<URI, PresentationWorkspaceSnapshot>()
    private val changedGraphs = mutableSetOf<URI>()
    private val inventorySequences = mutableMapOf<URI, Long>()
    private val pendingFileChanges = linkedSetOf<URI>()
    private val discoveryWorkers = mutableSetOf<Thread>()
    private var notifications = CompletableFuture.completedFuture(Unit)

    @Volatile
    private var closed = false

    fun open(root: URI): Result<ProjectSnapshot> {
        if (closed) return workspaceFailure("workspace.closed", "The editor workspace is closed.")
        val path = localPath(root)
        val canonical = path?.let(::canonical)
        return if (path == null || canonical == null) {
            workspaceFailure("workspace.root", "Choose an existing local project folder.")
        } else {
            if (path != canonical) synchronized(this) { if (!closed) aliases[path] = canonical }
            read(canonical.toUri())
        }
    }

    @Synchronized
    fun openPresentation(
        root: URI,
        project: URI? = null,
    ): Result<PresentationWorkspaceSnapshot> {
        val path = localPath(root)
        val canonical = path?.let(::canonical)
        return when {
            closed -> {
                workspaceFailure("workspace.closed", "The editor workspace is closed.")
            }

            canonical == null -> {
                workspaceFailure("workspace.root", "Choose an existing local project folder.")
            }

            project != null -> {
                val parent = localPath(project)?.let(::canonical)
                if (parent == null || canonical == parent || owner(canonical) != parent.toUri()) {
                    workspaceFailure("workspace.root", "Choose a storyboard module of the selected project.")
                } else {
                    readPresentation(canonical.toUri())
                }
            }

            else -> {
                if (path != canonical) aliases[checkNotNull(path)] = canonical
                val resolved = canonical.toUri()
                val added = roots.add(resolved)
                val result = readPresentation(resolved)
                if (added && result is Result.Failure) roots.remove(resolved)
                result
            }
        }
    }

    @Synchronized
    fun currentPresentation(workspace: WorkspaceRef): Result<PresentationWorkspaceSnapshot> {
        if (closed) return workspaceFailure("workspace.closed", "The editor workspace is closed.")
        val current =
            presentations[workspace.root]
                ?: return workspaceFailure("workspace.revision", "Open the current Presentation workspace first.")
        if (current.workspace !=
            workspace
        ) {
            return workspaceFailure("workspace.revision", "Refresh the selected workspace revision.")
        }
        return when (val fresh = readPresentation(workspace.root)) {
            is Result.Failure -> {
                fresh
            }

            is Result.Success -> {
                if (fresh.value.workspace == workspace) {
                    fresh
                } else {
                    workspaceFailure("workspace.revision", "Refresh the selected workspace revision.")
                }
            }
        }
    }

    @Synchronized
    fun presentationFor(resource: URI): PresentationWorkspaceSnapshot? =
        presentations[resource] ?: owner(resource)?.let(presentations::get)

    private fun readPresentation(root: URI): Result<PresentationWorkspaceSnapshot> {
        val result = projects.openPresentation(root)
        when (result) {
            is Result.Failure -> {
                if (root in roots && root in presentations && snapshots[root] == null) {
                    remove(root)
                } else {
                    presentations.remove(root)
                }
            }

            is Result.Success -> {
                val previous = presentations.put(root, result.value)
                if (root in roots && previous != result.value) {
                    changed(ProjectChange(root, snapshots[root], result.value.problems, presentation = result.value))
                }
            }
        }
        return result
    }

    fun discover(folder: URI) {
        val path = localPath(folder) ?: return
        val directory = canonical(path) ?: return
        val registered =
            synchronized(this) {
                if (closed) {
                    false
                } else {
                    folders[path] = directory
                    if (path != directory) aliases[path] = directory
                    true
                }
            }
        if (registered) discoverProjects(path, directory)
    }

    private fun discoverProjects(
        path: Path,
        directory: Path,
    ) {
        val worker = Thread.currentThread()
        synchronized(this) {
            if (closed) return
            discoveryWorkers.add(worker)
        }
        try {
            val candidates = WorkspaceDiscovery.projects(directory).map(Path::toUri)
            val unresolved = synchronized(this) { candidates.filterNot(snapshots::containsKey) }
            for (root in unresolved) announceIdentity(root)
            for (root in candidates) {
                if (!closed && WorkspaceDiscovery.presentation(Path.of(root))) openPresentation(root)
            }
            for (root in unresolved) {
                if (synchronized(this) { !closed && folders[path] == directory }) read(root)
            }
        } finally {
            synchronized(this) { discoveryWorkers.remove(worker) }
        }
    }

    private fun announceIdentity(root: URI) {
        val identity = (projects.open(root, discoverTargets = false) as? Result.Success)?.value ?: return
        synchronized(this) {
            if (!closed && root !in snapshots) {
                roots.add(root)
                publish(root, Result.success(identity), gradleInputsChanged = false, hadStaleGradle = false)
            }
        }
    }

    fun discoverInBackground(folders: List<URI>) {
        schedule { folders.forEach(::discover) }
    }

    private fun read(
        root: URI,
        gradleInputsChanged: Boolean = false,
    ): Result<ProjectSnapshot> =
        synchronized(nativeReads) {
            val hadStaleGradle =
                synchronized(this) {
                    if (closed) return workspaceFailure("workspace.closed", "The editor workspace is closed.")
                    roots.add(root)
                    root in changedGraphs
                }
            // Capability discovery can wait on a native SDK process. The Presentation
            // request path must retain access to workspace state while that request is in flight.
            val result = projects.open(root, gradleInputsChanged)
            synchronized(this) {
                if (!closed && root in roots) publish(root, result, gradleInputsChanged, hadStaleGradle)
            }
            result
        }

    private fun publish(
        root: URI,
        result: Result<ProjectSnapshot>,
        gradleInputsChanged: Boolean,
        hadStaleGradle: Boolean,
    ) {
        when (result) {
            is Result.Success -> {
                val project = result.value
                val previous = snapshots.put(root, project)
                project.presentation?.let { presentations[root] = it } ?: presentations.remove(root)
                if (previous?.workspace != project.workspace) changedGraphs.remove(root)
                if (gradleInputsChanged && project.declaredModules.isEmpty() && project.targets.isNotEmpty()) {
                    changedGraphs.add(root)
                }
                val needsImport = root in changedGraphs
                if (previous != project || needsImport != hadStaleGradle) {
                    changed(ProjectChange(root, project, project.problems, needsImport, project.presentation))
                }
            }

            is Result.Failure -> {
                changedGraphs.remove(root)
                snapshots.remove(root)?.let { projects.close(it.workspace) }
                val standalone = WorkspaceDiscovery.presentation(Path.of(root))
                if (standalone) {
                    readPresentation(root)
                } else {
                    presentations.remove(root)
                    changed(ProjectChange(root, null, result.diagnostics))
                }
            }
        }
    }

    @Synchronized
    fun current(workspace: WorkspaceRef): Result<ProjectSnapshot> =
        if (snapshots[workspace.root]?.workspace == workspace) {
            projects.current(workspace)
        } else {
            workspaceFailure("workspace.revision", "Select the current workspace revision.")
        }

    @Synchronized
    fun requireTarget(ref: TargetRef): Result<TargetModel> =
        if (ref.workspace.root in changedGraphs) {
            workspaceFailure("workspace.graph-changed", "Prepare the changed project before using its targets.")
        } else {
            contextTarget(ref)
        }

    /** Resolves a read-only menu selection, including a target that needs Gradle preparation. */
    @Synchronized
    fun contextTarget(ref: TargetRef): Result<TargetModel> {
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
    fun projectFor(uri: URI): ProjectSnapshot? = owner(uri)?.let(snapshots::get)

    @Synchronized
    fun targetsFor(
        uri: URI,
        includeUnprepared: Boolean = false,
    ): List<TargetModel> =
        projectFor(uri)
            ?.takeUnless { !includeUnprepared && it.workspace.root in changedGraphs }
            ?.let {
                (projects.forSource(it.workspace, sourceUri(uri)) as? Result.Success)?.value
            }.orEmpty()

    @Synchronized
    fun targetFor(uri: URI): TargetModel? {
        val options = targetsFor(uri)
        val active = projectFor(uri)?.active
        return options.firstOrNull { it.ref == active } ?: options.singleOrNull()
    }

    private fun owner(uri: URI): URI? {
        val file = workspacePath(sourceUri(uri)) ?: return null
        return owner(file)
    }

    private fun owner(file: Path): URI? =
        roots
            .asSequence()
            .mapNotNull { root -> localPath(root)?.let { root to it } }
            .filter { (_, path) -> file.startsWith(path) }
            .maxByOrNull { (_, path) -> path.nameCount }
            ?.first

    @Synchronized
    fun select(ref: TargetRef): Result<TargetModel> {
        val checked = requireTarget(ref)
        if (checked is Result.Failure) return checked
        return when (val selected = projects.select(ref)) {
            is Result.Failure -> {
                selected
            }

            is Result.Success -> {
                when (val current = projects.current(ref.workspace)) {
                    is Result.Failure -> {
                        current
                    }

                    is Result.Success -> {
                        accept(current.value)
                        selected
                    }
                }
            }
        }
    }

    @Synchronized
    fun accept(project: ProjectSnapshot) {
        val workspace = project.workspace
        val previous = snapshots[workspace.root] ?: return
        if (workspace.id != previous.workspace.id || workspace.revision < previous.workspace.revision) return
        val current = (projects.current(workspace) as? Result.Success)?.value
        if (current != null && current != previous) {
            if (workspace.revision > previous.workspace.revision) changedGraphs.remove(workspace.root)
            snapshots[workspace.root] = current
            current.presentation?.let { presentations[workspace.root] = it } ?: presentations.remove(workspace.root)
            changed(
                ProjectChange(
                    workspace.root,
                    current,
                    current.problems,
                    workspace.root in changedGraphs,
                    current.presentation,
                ),
            )
        }
    }

    @Synchronized
    fun requires(capability: String): Boolean =
        snapshots.values.any { snapshot ->
            snapshot.workspace.root !in changedGraphs &&
                snapshot.targets.any { capability in it.capabilities.available }
        }

    @Synchronized
    fun navigationTargets(): List<TargetModel> =
        snapshots.values
            .filter { it.workspace.root !in changedGraphs }
            .flatMap { snapshot -> snapshot.targets.filter { "editor.navigate" in it.capabilities.available } }

    @Synchronized
    fun supports(
        target: TargetRef,
        capability: String,
    ): Boolean =
        target.workspace.root !in changedGraphs &&
            snapshots[target.workspace.root]?.targets.orEmpty().any {
                it.ref == target &&
                    capability in it.capabilities.available
            }

    override fun symbol(params: WorkspaceSymbolParams): CompletableFuture<WorkspaceSymbols> =
        searchSymbols?.invoke(params) ?: CompletableFuture.completedFuture(Either.forLeft(emptyList()))

    override fun didChangeConfiguration(params: DidChangeConfigurationParams) {
        schedule { refreshConfiguration() }
    }

    private fun refreshConfiguration() {
        synchronized(this) { roots.toList() }.forEach { read(it) }
    }

    @Synchronized
    override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {
        if (closed) return
        val waiting = pendingFileChanges.isNotEmpty()
        params.changes.mapNotNullTo(pendingFileChanges) { event -> uri(event.uri) }
        if (!waiting && pendingFileChanges.isNotEmpty()) schedule(::refreshWatched)
    }

    private fun refreshWatched() {
        val (added, refreshed) =
            synchronized(this) {
                if (closed) return
                val paths =
                    pendingFileChanges
                        .mapNotNull { workspacePath(sourceUri(it)) }
                        .filter(WorkspaceDiscovery::watches)
                        .distinct()
                pendingFileChanges.clear()
                val added = addedProjects(paths)
                val refreshed =
                    paths.groupBy(::owner).mapNotNull { (root, inputs) ->
                        if (root == null || root in added) null else watchedProject(root, inputs)
                    }
                added to refreshed
            }
        added.forEach { read(it) }
        for (change in refreshed) {
            if (change.readProject) read(change.root, change.gradle)
            publishInventory(change.root, change.sections)
        }
    }

    private fun addedProjects(paths: List<Path>): Set<URI> =
        paths
            .filter(WorkspaceWatchedInputs::updatesProject)
            .mapNotNull { WorkspaceDiscovery.presentationRoot(it) ?: it.parent }
            .distinct()
            .filter { directory ->
                val parent = owner(directory)?.let(::localPath)
                val insideFolder =
                    folders.values.any { folder ->
                        WorkspaceDiscovery.contained(folder, directory, discovery = true)
                    }
                directory.toUri() !in roots && insideFolder && WorkspaceDiscovery.recognizes(directory, parent)
            }.mapTo(linkedSetOf(), Path::toUri)

    private fun watchedProject(
        root: URI,
        inputs: List<Path>,
    ): WatchedProject? {
        val directory = Path.of(root)
        val relevant = inputs.filter { WorkspaceDiscovery.contained(directory, it) }
        if (relevant.isEmpty()) return null
        val readProject =
            relevant.any { path ->
                val presentationRoot = WorkspaceDiscovery.presentationRoot(path)
                presentationRoot?.let { it == directory } ?: WorkspaceWatchedInputs.updatesProject(path)
            }
        return if (readProject && !WorkspaceDiscovery.recognizes(directory, null)) {
            remove(root)
            null
        } else {
            val gradle =
                relevant.any { path ->
                    WorkspaceDiscovery.changesGradle(path) || path.endsWith(WorkspaceWatchedInputs.TOOL_RUN_GRAPH)
                }
            val sections = relevant.flatMap { WorkspaceWatchedInputs.sections(directory.relativize(it)) }.toSet()
            WatchedProject(root, readProject, gradle, sections)
        }
    }

    @Synchronized
    private fun publishInventory(
        root: URI,
        sections: Set<WorkspaceInventorySection>,
    ) {
        val workspace = snapshots[root]?.workspace ?: presentations[root]?.workspace
        if (closed || workspace == null || sections.isEmpty()) return
        val sequence = (inventorySequences[root] ?: 0L) + 1
        inventorySequences[root] = sequence
        inventoryChanged(
            WorkspaceInventoryChange(
                workspace,
                sections.mapTo(linkedSetOf(), WorkspaceInventorySection::name),
                sequence,
            ),
        )
    }

    override fun didChangeWorkspaceFolders(params: DidChangeWorkspaceFoldersParams) {
        val removed = params.event.removed.mapNotNull { uri(it.uri) }
        val added = params.event.added.mapNotNull { uri(it.uri) }
        schedule {
            added.forEach(::discover)
            (removed - added.toSet()).forEach(::removeFolder)
        }
    }

    @Synchronized
    private fun removeFolder(folder: URI) {
        val path = localPath(folder) ?: return
        val directory = folders.remove(path) ?: return
        aliases.remove(path)
        val uncovered =
            (roots + presentations.keys).filter { root ->
                val project = localPath(root) ?: return@filter false
                project.startsWith(directory) && folders.values.none(project::startsWith)
            }
        uncovered.forEach(::remove)
    }

    @Synchronized
    private fun schedule(action: () -> Unit) {
        if (!closed) {
            notifications = notifications.handleAsync({ _, _ -> if (!closed) action() }, executor)
        }
    }

    @Synchronized
    fun remove(root: URI) {
        val path = localPath(root) ?: return
        val opened = aliases[path] ?: runCatching { path.toRealPath() }.getOrDefault(path)
        val directory = roots.firstOrNull { localPath(it) == opened } ?: root
        val wasProject = roots.remove(directory)
        inventorySequences.remove(directory)
        aliases.values.removeAll { it == opened }
        changedGraphs.remove(directory)
        val project = snapshots.remove(directory)
        val presentation = presentations.remove(directory)
        (project?.workspace ?: presentation?.workspace)?.let(projects::close)
        if (wasProject) changed(ProjectChange(directory, null, emptyList()))
    }

    @Synchronized
    override fun close() {
        closed = true
        discoveryWorkers.forEach(Thread::interrupt)
        notifications.cancel(true)
        folders.clear()
        pendingFileChanges.clear()
        inventorySequences.clear()
        (
            snapshots.values.map(ProjectSnapshot::workspace) +
                presentations.values.map(PresentationWorkspaceSnapshot::workspace)
        ).distinctBy(WorkspaceRef::id)
            .forEach(projects::close)
        snapshots.clear()
        presentations.clear()
        roots.clear()
        aliases.clear()
        changedGraphs.clear()
    }

    private fun canonical(path: Path): Path? = runCatching { path.toRealPath().takeIf(Files::isDirectory) }.getOrNull()
}

private data class WatchedProject(
    val root: URI,
    val readProject: Boolean,
    val gradle: Boolean,
    val sections: Set<WorkspaceInventorySection>,
)

internal data class ProjectChange(
    val root: URI,
    val project: ProjectSnapshot?,
    val diagnostics: List<Diagnostic>,
    val needsImport: Boolean = false,
    val presentation: PresentationWorkspaceSnapshot? = null,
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
