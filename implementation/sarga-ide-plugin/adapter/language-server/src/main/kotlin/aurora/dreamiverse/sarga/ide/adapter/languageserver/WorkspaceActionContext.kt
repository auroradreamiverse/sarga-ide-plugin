package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Resolves the selected resource against current workspace ownership before presenting editor actions. */
internal class WorkspaceActionContext(
    private val workspaces: SargaWorkspaceService,
    private val sources: LspActionSources,
    private val actions: WorkspaceActionCatalogue,
    private val evidenceActions: EvidenceActionChoices,
    private val workflowActions: WorkflowActionContext,
) {
    fun resolve(request: ActionContextSelection): Result<ActionContextResult> {
        val subject = request.subject
        val count = subject?.let { listOfNotNull(it.resource, it.source, it.target, it.evidence, it.workflow).size }
        return when {
            subject == null || count != 1 -> {
                workspaceFailure(
                    "actions.subject",
                    "Choose one resource, source range, target, creative reference or workflow selection.",
                )
            }

            subject.target != null -> {
                resolveTarget(request, subject.target)
            }

            subject.evidence != null -> {
                resolveEvidence(request, subject.evidence)
            }

            subject.workflow != null -> {
                workflowActions.resolve(request.workspace, subject.workflow)
            }

            else -> {
                val resource = subject.source?.uri ?: subject.resource
                if (resource == null) invalidResource() else resolveResource(request, resource)
            }
        }
    }

    private fun resolveTarget(
        request: ActionContextSelection,
        ref: TargetRef,
    ): Result<ActionContextResult> {
        if (request.workspace != null && request.workspace != ref.workspace) return stale()
        val snapshot = workspaces.current(ref.workspace)
        return when (val target = workspaces.contextTarget(ref)) {
            is Result.Failure -> {
                target
            }

            is Result.Success -> {
                val scope = ActionContextScope(ref.workspace, ref.moduleRoot, null, ref.module, ref)
                val project = (snapshot as? Result.Success)?.value
                publish(scope, actions.target(target.value, project))
            }
        }
    }

    private fun resolveEvidence(
        request: ActionContextSelection,
        evidence: ActionEvidenceSelection,
    ): Result<ActionContextResult> {
        val refs = listOfNotNull(evidence.storyboard?.board, evidence.asset, evidence.result)
        val ref = refs.singleOrNull()
        val target = ref?.target
        return when {
            ref == null || target == null -> {
                workspaceFailure("actions.evidence", "Choose one exact creative reference on a current target.")
            }

            !evidence.validSavedFrame() -> {
                workspaceFailure("actions.media-frame", "Choose one valid frame from the exact retained result.")
            }

            request.workspace != null && request.workspace != target.workspace -> {
                stale()
            }

            else -> {
                when (val model = workspaces.requireTarget(target)) {
                    is Result.Failure -> {
                        model
                    }

                    is Result.Success -> {
                        val scope =
                            ActionContextScope(target.workspace, ref.uri, ref.source, target.module, target, evidence)
                        when (val offered = evidenceActions.resolve(evidence, model.value)) {
                            is Result.Failure -> offered
                            is Result.Success -> publish(scope, offered.value)
                        }
                    }
                }
            }
        }
    }

    private fun resolveResource(
        request: ActionContextSelection,
        resource: URI,
    ): Result<ActionContextResult> {
        val current = workspaces.projectFor(resource)
        val presentation = workspaces.presentationFor(resource)
        val local = workspacePath(workspaces.sourceUri(resource))
        return when {
            local == null -> {
                invalidResource()
            }

            request.workspace != null && request.workspace != (current?.workspace ?: presentation?.workspace) -> {
                stale()
            }

            else -> {
                val source = request.subject?.source
                if (source == null) {
                    contextualResource(resource, local, current, null)
                } else {
                    when (val versioned = sources.resolve(source)) {
                        is Result.Failure -> {
                            versioned
                        }

                        is Result.Success -> {
                            contextualResource(resource, local, current, versioned.value)
                        }
                    }
                }
            }
        }
    }

    private fun contextualResource(
        resource: URI,
        path: Path,
        project: ProjectSnapshot?,
        source: ResolvedActionSource?,
    ): Result<ActionContextResult> {
        val module = owningModule(path, project)
        val candidates = candidates(resource, path, project, module)
        val preferred = project?.active?.takeIf { active -> candidates.any { it.ref == active } }
        val isSource = path.fileName.toString().endsWith(".sarga", ignoreCase = true)
        val resolved = source ?: path.takeIf { isSource && candidates.isNotEmpty() }?.let(sources::saved)
        val presentation = workspaces.presentationFor(resource)
        val scope =
            ActionContextScope(
                project?.workspace ?: presentation?.workspace,
                path.toUri(),
                resolved?.span,
                module,
                preferred,
            )
        val directory = Files.isDirectory(path)
        val options =
            when {
                isSource -> actions.source(scope, project, candidates, resolved)
                directory || isProjectFile(path) -> actions.project(scope, project, candidates, directory)
                else -> emptyList()
            }
        return if (resolved != null && !sources.isCurrent(resolved)) {
            workspaceFailure("actions.source-stale", "Select the action in the current source revision.")
        } else {
            publish(
                scope,
                (options + actions.presentationViews(presentation, path.toUri())).distinctBy { it.id },
                presentationOnly = project == null && presentation != null,
            )
        }
    }

    private fun candidates(
        resource: URI,
        path: Path,
        project: ProjectSnapshot?,
        module: String?,
    ): List<TargetModel> {
        val sargaSource = path.fileName.toString().endsWith(".sarga", ignoreCase = true)
        val eligible =
            when {
                project == null -> emptyList()
                sargaSource -> workspaces.targetsFor(resource, includeUnprepared = true)
                module == null || module == ":" -> project.targets
                else -> project.targets.filter { it.ref.module == module || it.ref.module.startsWith("$module:") }
            }
        return eligible.sortedWith(compareBy({ it.ref.module }, { it.ref.target }))
    }

    private fun owningModule(
        path: Path,
        project: ProjectSnapshot?,
    ): String? =
        project
            ?.declaredModules
            .orEmpty()
            .entries
            .mapNotNull { (module, directory) -> localPath(directory)?.let { module to it } }
            .filter { (_, directory) -> path.startsWith(directory) }
            .maxByOrNull { (_, directory) -> directory.nameCount }
            ?.first

    private fun publish(
        scope: ActionContextScope,
        options: List<ContextualAction>,
        presentationOnly: Boolean = false,
    ): Result<ActionContextResult> {
        val current =
            scope.workspace?.let { workspace ->
                if (presentationOnly) workspaces.currentPresentation(workspace) else workspaces.current(workspace)
            }
        return if (current is Result.Failure) stale() else Result.success(ActionContextResult(scope, options))
    }

    private fun invalidResource(): Result.Failure =
        workspaceFailure("actions.resource", "Choose a local resource in the editor.")

    private fun stale(): Result.Failure =
        workspaceFailure("actions.workspace-stale", "Select an action from the current project revision.")

    private fun isProjectFile(path: Path): Boolean = path.fileName.toString() in projectFiles

    private companion object {
        val projectFiles =
            setOf(
                "sarga.project.json",
                "sarga.build.json",
                "sarga.run.json",
                "gradle.properties",
                "build.gradle",
                "build.gradle.kts",
                "settings.gradle",
                "settings.gradle.kts",
            )
    }
}
