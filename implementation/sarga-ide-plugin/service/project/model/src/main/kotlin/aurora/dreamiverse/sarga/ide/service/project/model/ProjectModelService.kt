package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildActionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchy
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewer
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementSet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectModelPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

class ProjectModelService(
    private val gradle: GradleAccess,
    private val sdk: SdkProjectAccess,
    builds: BuildActionAccess,
) : ProjectModelPort {
    private val snapshots = WorkspaceModels()
    private val resolver = TargetResolver(sdk, builds)
    private val imports = mutableMapOf<WorkspaceRef, ProjectImport>()

    @Synchronized
    override fun open(
        root: Uri,
        gradleInputsChanged: Boolean,
        discoverTargets: Boolean,
    ): Result<ProjectSnapshot> {
        val directory = directory(root) ?: return projectFailure("project.root", "Choose an existing local project directory.")
        val uri = directory.toUri()
        val standalone = presentationDeclared(directory)
        return if (standalone && !sargaDeclared(directory)) {
            projectFailure("PRESENTATION_ONLY_PROJECT", "Open the workspace through the Presentation catalogue.")
        } else {
            when (val dialect = gradle.dialect(uri)) {
                is Result.Failure -> dialect
                is Result.Success -> {
                    if (discoverTargets) {
                        if (standalone) discoverPresentation(directory) else snapshots.clearPresentation(uri)
                        loadDeclared(uri, dialect.value, gradleInputsChanged)
                    } else {
                        Result.success(snapshots.open(uri, dialect.value, sdk.publishedModules(uri)))
                    }
                }
            }
        }
    }

    override fun openPresentation(root: Uri): Result<PresentationWorkspaceSnapshot> =
        synchronized(snapshots) {
            val directory =
                directory(root) ?: return projectFailure("project.root", "Choose an existing local project directory.")
            if (!presentationDeclared(directory)) {
                snapshots.clearPresentation(directory.toUri())?.let(sdk::close)
                return projectFailure(
                    "PRESENTATION_PROJECT_UNAVAILABLE",
                    "The workspace has no Presentation catalogue or lock.",
                )
            }
            Result.success(discoverPresentation(directory))
        }

    private fun discoverPresentation(directory: Path): PresentationWorkspaceSnapshot =
        synchronized(snapshots) {
            val workspace = snapshots.reference(directory.toUri())
            val catalogue = directory.resolve(PRESENTATION_CATALOGUE)
            val problems = mutableListOf<Diagnostic>()
            val localCatalogue = catalogue.takeIf { Files.exists(it, NOFOLLOW_LINKS) }
            val digest =
                localCatalogue?.let { path ->
                    try {
                        require(path.toRealPath() == path && Files.isRegularFile(path, NOFOLLOW_LINKS))
                        val data = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(CATALOGUE_LIMIT + 1) }
                        require(data.size in 1..CATALOGUE_LIMIT)
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))
                    } catch (_: Exception) {
                        problems +=
                            projectFailure(
                                "PRESENTATION_CATALOGUE_INVALID",
                                "The Presentation catalogue could not be read.",
                            ).diagnostics
                        null
                    }
                }
            val installed =
                when (val result = sdk.presentationInstallation(workspace)) {
                    is Result.Success -> {
                        result.value
                    }

                    is Result.Failure -> {
                        problems += result.diagnostics
                        null
                    }
                }
            snapshots.publishPresentation(
                PresentationWorkspaceSnapshot(
                    workspace,
                    localCatalogue?.takeIf { digest != null }?.toUri(),
                    digest,
                    installed,
                    problems,
                ),
            )
        }

    private fun loadDeclared(
        root: Uri,
        dialect: SourceDialect,
        gradleInputsChanged: Boolean,
    ): Result<ProjectSnapshot> {
        val current = snapshots.open(root, dialect)
        val discovered = sdk.declaredTargets(current.workspace, dialect)
        val previous =
            if (current.dialect != dialect && discovered is Result.Failure) {
                close(current.workspace)
                val directory = Path.of(root)
                if (presentationDeclared(directory)) discoverPresentation(directory)
                snapshots.open(root, dialect).workspace
            } else {
                current.workspace
            }
        val published = snapshots.publishDeclared(previous, dialect, discovered, gradleInputsChanged)
        if (published is Result.Success && published.value.workspace != previous) {
            imports.remove(previous)?.cancel()
        }
        return published
    }

    @Synchronized
    override fun refresh(workspace: WorkspaceRef, grant: ActionGrant): Operation<ProjectSnapshot> {
        if (grant.workspace != workspace || grant.action != "gradle.import" || !grant.trusted || grant.confirmation.isBlank()) {
            return ProjectImport.rejected(projectFailure("project.unapproved", "Approve Gradle import for this workspace."))
        }
        val current = snapshots.read(workspace)
        if (current is Result.Failure) return ProjectImport.rejected(current)
        if (workspace in imports) {
            return ProjectImport.rejected(projectFailure("project.import-active", "A Gradle import is already running for this workspace."))
        }

        val next = workspace.copy(revision = workspace.revision + 1)
        val operation = ProjectImport(
            gradle.readModel(next, grant.copy(workspace = next)),
            accept = { snapshots.publish(workspace, it) },
            finish = { finish(workspace, it) },
        )
        imports[workspace] = operation
        operation.start()
        return operation
    }

    override fun select(target: TargetRef): Result<TargetModel> = when (val current = snapshots.read(target.workspace)) {
        is Result.Failure -> current
        is Result.Success -> when (val resolved = resolver.resolve(current.value, target)) {
            is Result.Failure -> resolved
            is Result.Success -> snapshots.select(resolved.value)
        }
    }

    override fun forSource(workspace: WorkspaceRef, uri: Uri): Result<List<TargetModel>> =
        when (val current = snapshots.read(workspace)) {
            is Result.Failure -> current
            is Result.Success -> resolver.forSource(current.value, uri)
        }

    override fun buildHierarchy(workspace: WorkspaceRef): Result<BuildHierarchy> =
        when (val current = snapshots.read(workspace)) {
            is Result.Failure -> {
                current
            }

            is Result.Success -> {
                val hierarchy = sdk.buildHierarchy(current.value)
                when (val checked = snapshots.read(workspace)) {
                    is Result.Failure -> checked
                    is Result.Success -> hierarchy
                }
            }
        }

    override val buildItemReview =
        BuildItemReviewer { query ->
            when (val current = snapshots.read(query.target.workspace)) {
                is Result.Success -> sdk.reviewBuildItem(current.value, query)
                is Result.Failure -> current
            }
        }

    override fun buildItemSource(query: BuildItemSourceQuery): Result<SourceSpan> =
        when (val current = snapshots.read(query.workspace)) {
            is Result.Success -> sdk.buildItemSource(current.value, query)
            is Result.Failure -> current
        }

    override fun measurements(query: BuildMeasurementQuery): Result<BuildMeasurementSet> =
        when (val current = snapshots.read(query.workspace)) {
            is Result.Failure -> current
            is Result.Success -> sdk.measurements(query)
        }

    override fun current(workspace: WorkspaceRef): Result<ProjectSnapshot> = snapshots.read(workspace)

    @Synchronized
    override fun close(workspace: WorkspaceRef) {
        val active = snapshots.discard(workspace) ?: return
        imports.keys.filter { it.id == active.id }.forEach { imports.remove(it)?.cancel() }
        gradle.close(active)
        sdk.close(active)
    }

    @Synchronized
    private fun finish(workspace: WorkspaceRef, terminal: Result<ProjectSnapshot>) {
        if (terminal is Result.Failure) snapshots.report(workspace, terminal)
        imports.remove(workspace)
    }

    private companion object {
        const val CATALOGUE_LIMIT = 4 * 1024 * 1024
    }
}

private fun directory(root: Uri): Path? =
    try {
        Path.of(root).toRealPath().takeIf(Files::isDirectory)
    } catch (_: Exception) {
        null
    }

private fun presentationDeclared(directory: Path): Boolean =
    listOf(PRESENTATION_CATALOGUE, "gradle/presentation.lock.json").any {
        Files.exists(directory.resolve(it), NOFOLLOW_LINKS)
    }

private const val PRESENTATION_CATALOGUE = "src/main/storyboards/library.yaml"

private fun sargaDeclared(directory: Path): Boolean {
    if (Files.exists(directory.resolve("sarga.project.json"), NOFOLLOW_LINKS) ||
        Files.isDirectory(directory.resolve("src/main/sarga"), NOFOLLOW_LINKS)
    ) {
        return true
    }
    val properties = directory.resolve("gradle.properties")
    return Files.isRegularFile(properties, NOFOLLOW_LINKS) &&
        runCatching {
            Files.newInputStream(properties, NOFOLLOW_LINKS).use { input ->
                val bytes = input.readNBytes(PROPERTIES_LIMIT + 1)
                bytes.size <= PROPERTIES_LIMIT &&
                    Properties().apply { load(bytes.inputStream()) }.containsKey("sarga.dialect")
            }
        }.getOrDefault(false)
}

private const val PROPERTIES_LIMIT = 64 * 1024
