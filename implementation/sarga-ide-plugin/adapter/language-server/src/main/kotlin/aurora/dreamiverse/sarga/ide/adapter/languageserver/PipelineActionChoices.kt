package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

/** Keeps contextual pipeline actions bound to the exact saved definition and selected graph stage. */
internal class PipelineActionChoices(
    private val clients: SargaClientComposition,
    private val workspaces: SargaWorkspaceService,
) {
    fun resolve(
        selection: PipelineContextSelection,
        target: TargetModel,
    ): Result<List<ContextualAction>> {
        val request = selection.request
        val graph = selection.graph
        val root = Path.of(target.ref.workspace.root)
        val path = localPath(request.pipeline.uri)
        val registered = request.registration
        val matchingRegistration = registered == null || registered.ref == request.pipeline
        return when {
            request.target != target.ref || request.pipeline.target != target.ref ||
                !matchingRegistration -> {
                workspaceFailure("actions.pipeline", "Select the exact pipeline registration for this target.")
            }

            !currentSource(path, root, request.pipeline.identity) -> {
                workspaceFailure("pipeline.source-changed", "Choose the current saved pipeline definition.")
            }

            graph != null && !matchesGraph(selection) -> {
                workspaceFailure("actions.pipeline-graph", "Open the current graph for the selected pipeline.")
            }

            request.stageId != null &&
                (request.graphRevision.isNullOrBlank() || graph?.nodes?.any { it.id == request.stageId } != true) -> {
                workspaceFailure("actions.pipeline-stage", "Choose a stage from the exact selected graph revision.")
            }

            else -> {
                Result.success(choices(selection, target))
            }
        }
    }

    private fun matchesGraph(selection: PipelineContextSelection): Boolean {
        val graph = checkNotNull(selection.graph)
        val request = selection.request
        return graph.pipeline == request.pipeline &&
            (request.graphRevision == null || request.graphRevision == graph.revision)
    }

    private fun choices(
        selection: PipelineContextSelection,
        target: TargetModel,
    ): List<ContextualAction> =
        buildList {
            val request = selection.request
            val chosen =
                candidate(
                    target,
                ).copy(workflow = ContextualWorkflowChoice(pipeline = request.copy(grant = null)))
            add(action("pipeline.view", "View Pipeline", listOf(chosen)))
            add(action("pipeline.results", "View Pipeline Results", listOf(chosen)))
            val unavailable =
                capabilityDiagnostic(target, "pipeline.start").takeUnless {
                    request.stageId == null && "run pipeline search" in target.capabilities.available
                }
            val diagnostic =
                when {
                    request.registration?.runnable != true -> {
                        noSelection("a runnable pipeline registration")
                    }

                    request.stageId != null && selection.graph?.resolved != true -> {
                        noSelection(
                            "a resolved pipeline graph",
                        )
                    }

                    else -> {
                        unavailable
                    }
                }
            val executable = chosen.copy(diagnostic = diagnostic)
            if (request.stageId == null) {
                add(action("pipeline.run", "Run Pipeline", listOf(executable)))
            } else {
                add(action("pipeline.run-stage", "Run Selected Stage", listOf(executable)))
            }
        }

    fun standalone(
        expected: WorkspaceRef?,
        source: PipelineSourceSelection,
        selection: ActionWorkflowSelection,
    ): Result<ActionContextResult> {
        val path =
            localPath(source.uri)
                ?: return workspaceFailure(
                    "actions.pipeline-source",
                    "Select an exact saved local pipeline definition.",
                )
        val project = workspaces.projectFor(source.uri)
        val root = project?.let { Path.of(it.workspace.root) } ?: path.parent
        val workspace = root?.let { project?.workspace ?: WorkspaceRef("pipeline-source:${it.toUri()}", it.toUri(), 0) }
        return when {
            root == null || workspace == null -> {
                workspaceFailure("actions.pipeline-source", "Select a local pipeline directory.")
            }

            expected != null && expected != workspace -> {
                staleDefinition()
            }

            !currentSource(path, root, source.contentDigest) -> {
                workspaceFailure("pipeline.source-changed", "Choose the current saved pipeline definition.")
            }

            else -> {
                publishStandalone(project, workspace, source, selection)
            }
        }
    }

    private fun publishStandalone(
        project: ProjectSnapshot?,
        workspace: WorkspaceRef,
        source: PipelineSourceSelection,
        selection: ActionWorkflowSelection,
    ): Result<ActionContextResult> {
        val target = project?.let { it.active ?: it.targets.firstOrNull()?.ref }
        val sdk = target?.sdk ?: "sarga"
        val options = standaloneChoices(source, workspace, clients.pipelineSourceActions(workspace, sdk))
        return if (project != null && workspaces.current(project.workspace) is Result.Failure) {
            staleDefinition()
        } else {
            val scope = ActionContextScope(project?.workspace, source.uri, null, null, null, workflow = selection)
            Result.success(ActionContextResult(scope, options))
        }
    }

    private fun staleDefinition(): Result.Failure =
        workspaceFailure("actions.workspace-stale", "Select the current workspace revision for this definition.")

    private fun standaloneChoices(
        source: PipelineSourceSelection,
        workspace: WorkspaceRef,
        availability: Result<Set<PipelineSourceAction>>,
    ): List<ContextualAction> {
        val choices = (availability as? Result.Success)?.value.orEmpty()
        val problem = (availability as? Result.Failure)?.diagnostics?.firstOrNull()
        val selection = ContextualWorkflowChoice(pipelineSource = source, pipelineWorkspace = workspace)
        val display = Path.of(source.uri).fileName.toString()
        val inspect = ContextualActionCandidate(display, workflow = selection)
        val validate =
            inspect.copy(
                diagnostic =
                    problem ?: noSelection("an SDK with standalone pipeline validation").takeUnless {
                        PipelineSourceAction.VALIDATE in choices
                    },
            )
        val convert =
            PipelineSourceFormat.entries.map { format ->
                ContextualActionCandidate(
                    format.id,
                    workflow = selection.copy(pipelineFormat = format),
                    diagnostic =
                        problem ?: noSelection("an SDK with standalone pipeline conversion").takeUnless {
                            PipelineSourceAction.CONVERT in choices
                        },
                )
            }
        return listOf(
            action("pipeline.open-definition", "Inspect Definition", listOf(inspect)),
            action("pipeline.validate", "Validate Definition", listOf(validate)),
            action("pipeline.convert", "Convert Pipeline", convert),
        )
    }

    private fun currentSource(
        path: Path?,
        root: Path,
        identity: String,
    ): Boolean =
        try {
            val local = path?.takeIf { it.startsWith(root) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
            if (local != null && local.toRealPath() == local) {
                val digest = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(local, NOFOLLOW_LINKS).use { input ->
                    DigestInputStream(input, digest).transferTo(OutputStream.nullOutputStream())
                }
                HexFormat.of().formatHex(digest.digest()) == identity
            } else {
                false
            }
        } catch (_: IOException) {
            false
        }
}
