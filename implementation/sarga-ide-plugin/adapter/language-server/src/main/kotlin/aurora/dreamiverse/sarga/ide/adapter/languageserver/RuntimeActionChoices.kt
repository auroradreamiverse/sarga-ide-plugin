package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ExecutionClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel

/** Reads the selected run and debugger state without starting or controlling either. */
internal class RuntimeActionChoices(
    private val execution: ExecutionClientApi,
) {
    fun resolve(
        run: RunRef,
        target: TargetModel,
    ): Result<List<ContextualAction>> {
        val local = execution.runStatus(run)
        val session = (local as? Result.Success)?.value
        val inspection = inspect(run, target)
        val observation = (inspection as? Result.Success)?.value
        if (session == null && observation == null &&
            local is Result.Failure
        ) {
            if (run.nativeOperationId != null && run.nativeRunId != null) {
                return Result.success(listOf(resultsAction(run, target, null)))
            }
            return inspection as? Result.Failure ?: local
        }
        return Result.success(choices(run, target, session, inspection))
    }

    private fun inspect(
        run: RunRef,
        target: TargetModel,
    ): Result<RuntimeObservation>? {
        if (run.nativeRunId == null || run.sdkReview == null ||
            capabilityDiagnostic(target, "runtime.inspect") != null
        ) {
            return null
        }
        return execution.inspect(InspectionQuery(run, run.nativeBinding?.worldId, null, emptySet(), null))
    }

    private fun choices(
        run: RunRef,
        target: TargetModel,
        session: RunSession?,
        inspection: Result<RuntimeObservation>?,
    ): List<ContextualAction> =
        buildList {
            val observation = (inspection as? Result.Success)?.value
            val debugger = (execution.debugSession(run) as? Result.Success)?.value
            val workflow =
                ContextualWorkflowChoice(
                    run = run,
                    debugger = debugger,
                    artefacts = session?.logs.orEmpty(),
                    logUris = session?.liveLogs.orEmpty(),
                    runtime = observation,
                )
            val choice = candidate(target).copy(label = run.role, workflow = workflow)
            val live =
                session?.phase == OperationPhase.RUNNING || (session == null && observation?.availability == "live")
            val inspectProblem =
                (inspection as? Result.Failure)?.diagnostics?.firstOrNull()
                    ?: capabilityDiagnostic(target, "runtime.inspect")
                    ?: noSelection("a runtime inspection for this role").takeIf { observation == null }
            add(action("run.inspect", "Inspect Runtime", listOf(choice.copy(diagnostic = inspectProblem))))
            add(resultsAction(run, target, session))
            if (observation?.captureOptions.orEmpty().isNotEmpty() ||
                observation?.captureKinds.orEmpty().isNotEmpty()
            ) {
                add(captureAction(target, choice, observation))
            }
            if (workflow.artefacts.isNotEmpty() || workflow.logUris.isNotEmpty()) {
                add(action("run.logs", "View Logs", listOf(choice)))
            }
            if (debugger != null) {
                add(action("run.detach", "Detach", listOf(choice)))
            } else if (live) {
                val attach = choice.copy(diagnostic = capabilityDiagnostic(target, "debug.attach"))
                add(action("run.attach", "Attach Debugger", listOf(attach)))
            }
            if (live) add(action("run.stop", "Stop", listOf(choice)))
            add(action("run.restart", "Restart", listOf(choice)))
        }

    private fun resultsAction(
        run: RunRef,
        target: TargetModel,
        session: RunSession?,
    ): ContextualAction {
        val singleRole = session?.roles?.singleOrNull() == run
        val operation = run.nativeOperationId?.takeUnless { id ->
            session?.roles.orEmpty().any { other -> other != run && other.nativeOperationId == id }
        }
        val outputs = session?.outputs.orEmpty().filter { singleRole || operation != null && it.nativeOperationId == operation }
        val sharedLogs = !singleRole && (session?.logs.orEmpty().isNotEmpty() || session?.liveLogs.orEmpty().isNotEmpty())
        val evidence =
            ContextualRunResults(
                operation,
                session?.phase,
                outputs,
                session?.logs.orEmpty().takeIf { singleRole }.orEmpty(),
                session?.liveLogs.orEmpty().takeIf { singleRole }.orEmpty(),
                sharedLogs,
            )
        val choice =
            candidate(target).copy(
                label = run.role,
                workflow = ContextualWorkflowChoice(run = run, runResults = evidence),
            )
        return action("run.results", "View Run Results", listOf(choice))
    }

    private fun captureAction(
        target: TargetModel,
        choice: ContextualActionCandidate,
        observation: RuntimeObservation?,
    ): ContextualAction {
        val capability = capabilityDiagnostic(target, "runtime.capture")
        val scopes = observation?.captureOptions.orEmpty()
        val candidates =
            if (scopes.isEmpty()) {
                listOf(choice.copy(diagnostic = capability))
            } else {
                scopes.map { scope ->
                    choice.copy(
                        label = scope.id,
                        workflow = choice.workflow?.copy(capture = scope),
                        diagnostic =
                            capability ?: scope.prerequisites.firstOrNull()
                                ?: noSelection(
                                    "an eligible capture for this role",
                                ).takeUnless { scope.state == "supported" },
                    )
                }
            }
        return action("run.capture", "Capture Evidence", candidates)
    }
}
