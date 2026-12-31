package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.nio.file.Path

/** Keeps contextual pipeline actions bound to the exact saved definition and selected graph stage. */
internal class PipelineActionChoices(
    private val clients: SargaClientComposition,
    private val sources: PipelineSourceScopes,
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

            !matchesPipelineSource(path, root, request.pipeline.identity) -> {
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
            val publicRun =
                request.stageId == null && selection.graph?.resolved != true && request.profile == null &&
                    request.inputs.isEmpty() && request.inputBindings.orEmpty().isEmpty() &&
                    supportsPublicPipelineRun(target)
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

                    publicRun -> {
                        null
                    }

                    else -> {
                        reviewedPipelineRunDiagnostic(target)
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
    ): Result<ActionContextResult> =
        when (val scoped = sources.resolve(source, expected)) {
            is Result.Failure -> {
                scoped
            }

            is Result.Success -> {
                val binding = scoped.value
                val availability = clients.pipelineSourceActions(binding.workspace, binding.sdk)
                when (val current = sources.recheck(binding, source)) {
                    is Result.Failure -> {
                        current
                    }

                    is Result.Success -> {
                        val scope =
                            ActionContextScope(binding.project, source.uri, null, null, null, workflow = selection)
                        val options = standaloneChoices(source, binding, availability)
                        Result.success(ActionContextResult(scope, options))
                    }
                }
            }
        }

    private fun standaloneChoices(
        source: PipelineSourceSelection,
        binding: PipelineSourceBinding,
        availability: Result<Set<PipelineSourceAction>>,
    ): List<ContextualAction> {
        val choices = (availability as? Result.Success)?.value.orEmpty()
        val problem = (availability as? Result.Failure)?.diagnostics?.firstOrNull()
        val selection = ContextualWorkflowChoice(pipelineSource = source, pipelineWorkspace = binding.workspace)
        val display = Path.of(source.uri).fileName.toString()
        val inspect = ContextualActionCandidate(display, workflow = selection)
        val validate =
            inspect.copy(
                diagnostic =
                    problem ?: noSelection("an SDK with standalone pipeline validation").takeUnless {
                        PipelineSourceAction.VALIDATE in choices
                    },
            )
        val conversionProblem =
            pipelineConversionPrerequisite(binding)
                ?: problem
                ?: noSelection("an SDK with standalone pipeline conversion").takeUnless {
                    PipelineSourceAction.CONVERT in choices
                }
        val convert =
            PipelineSourceFormat.entries.map { format ->
                ContextualActionCandidate(
                    format.id,
                    workflow = selection.copy(pipelineFormat = format),
                    diagnostic = conversionProblem,
                )
            }
        return listOf(
            action("pipeline.open-definition", "Inspect Definition", listOf(inspect)),
            action("pipeline.validate", "Validate Definition", listOf(validate)),
            action("pipeline.convert", "Convert Pipeline", convert),
        )
    }
}
