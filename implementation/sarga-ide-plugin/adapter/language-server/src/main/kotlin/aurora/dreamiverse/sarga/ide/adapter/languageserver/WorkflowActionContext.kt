package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

/** Resolves the typed selection already shown in a workflow view. */
internal class WorkflowActionContext(
    private val workspaces: SargaWorkspaceService,
    private val operations: WorkflowOperations,
    clients: SargaClientComposition,
) {
    private val pipelines = PipelineActionChoices(clients, PipelineSourceScopes(workspaces))
    private val tests = TestActionChoices(clients)
    private val runtime = RuntimeActionChoices(clients.execution)

    fun resolve(
        workspace: WorkspaceRef?,
        requested: ActionWorkflowSelection,
    ): Result<ActionContextResult> {
        val pipeline = requested.pipeline
        val selection =
            if (pipeline == null) {
                requested
            } else {
                val request = pipeline.request
                requested.copy(pipeline = pipeline.copy(request = request.copy(inputBindings = request.inputBindings.orEmpty())))
            }
        val subjects =
            listOfNotNull(
                selection.pipeline,
                selection.pipelineSource,
                selection.test,
                selection.testResult,
                selection.run,
                selection.operationId,
            )
        return when {
            subjects.size != 1 -> workspaceFailure("actions.workflow", "Choose one exact workflow selection.")
            selection.operationId != null -> active(workspace, selection.operationId, selection)
            selection.pipelineSource != null -> pipelines.standalone(workspace, selection.pipelineSource, selection)
            else -> target(workspace, selection)
        }
    }

    private fun target(
        workspace: WorkspaceRef?,
        selection: ActionWorkflowSelection,
    ): Result<ActionContextResult> {
        val ref =
            selection.pipeline?.request?.target ?: selection.test?.test?.target
                ?: selection.testResult?.test?.target ?: selection.run?.build?.target
        return when {
            ref == null -> {
                workspaceFailure("actions.workflow", "Choose a workflow owned by a current target.")
            }

            workspace != null && workspace != ref.workspace -> {
                stale()
            }

            else -> {
                when (val target = workspaces.requireTarget(ref)) {
                    is Result.Failure -> target
                    is Result.Success -> publish(scope(selection, target.value), choices(selection, target.value))
                }
            }
        }
    }

    private fun scope(
        selection: ActionWorkflowSelection,
        target: TargetModel,
    ): ActionContextScope {
        val ref = target.ref
        val source = selection.test?.test?.source ?: selection.testResult?.test?.source
        val resource =
            selection.pipeline
                ?.request
                ?.pipeline
                ?.uri ?: source?.uri ?: selection.run?.build?.uri
        val pipeline = selection.pipeline?.let { it.copy(request = it.request.copy(grant = null)) }
        val subject = selection.copy(pipeline = pipeline)
        return ActionContextScope(ref.workspace, resource, source, ref.module, ref, workflow = subject)
    }

    private fun choices(
        selection: ActionWorkflowSelection,
        target: TargetModel,
    ): Result<List<ContextualAction>> =
        when {
            selection.pipeline != null -> pipelines.resolve(selection.pipeline, target)
            selection.test != null -> tests.run(selection.test, target)
            selection.testResult != null -> tests.result(selection.testResult, target)
            selection.run != null -> runtime.resolve(selection.run, target)
            else -> workspaceFailure("actions.workflow", "Choose one exact workflow selection.")
        }

    private fun active(
        workspace: WorkspaceRef?,
        id: String,
        selection: ActionWorkflowSelection,
    ): Result<ActionContextResult> =
        when (val found = operations.active(id, workspace)) {
            is Result.Failure -> {
                found
            }

            is Result.Success -> {
                val view = found.value
                val scope = ActionContextScope(view.workspace, null, null, null, null, workflow = selection)
                val progress = view.progress
                val logs = progress?.diagnostics.orEmpty().mapNotNull { it.log }
                val choice =
                    ContextualActionCandidate(id, workflow = ContextualWorkflowChoice(active = view, artefacts = logs))
                val options =
                    listOf(
                        action("operation.progress", "View Progress", listOf(choice)),
                        action(
                            "operation.logs",
                            "View Logs",
                            listOf(
                                choice.copy(
                                    diagnostic = noSelection("a log from this operation").takeIf { logs.isEmpty() },
                                ),
                            ),
                        ),
                        action("operation.cancel", "Cancel Operation", listOf(choice)),
                    )
                publish(scope, Result.success(options))
            }
        }

    private fun publish(
        scope: ActionContextScope,
        choices: Result<List<ContextualAction>>,
    ): Result<ActionContextResult> =
        when {
            choices is Result.Failure -> choices
            scope.workspace?.let(workspaces::current) is Result.Failure -> stale()
            else -> Result.success(ActionContextResult(scope, (choices as Result.Success).value))
        }

    private fun stale(): Result.Failure =
        workspaceFailure("actions.workspace-stale", "Select an action from the current project revision.")
}
