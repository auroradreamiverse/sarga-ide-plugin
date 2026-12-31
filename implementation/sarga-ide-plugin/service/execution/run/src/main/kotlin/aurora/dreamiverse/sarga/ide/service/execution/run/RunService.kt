package aurora.dreamiverse.sarga.ide.service.execution.run

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

class RunService(private val sdk: SdkRunAccess) : RunPort {
    private val sessions = RunSessions()

    override fun destinations(target: TargetRef): Result<List<RunDestination>> = sdk.destinations(target)

    override fun destinationOptions(query: RunDestinationQuery): Result<List<RunDestination>> =
        sdk.destinationOptions(query)

    override fun resolve(request: LaunchRequest): Result<LaunchPlan> {
        val build = request.build
        if (request.destinationId.isBlank() || request.variant.isBlank() ||
            request.roles.any(String::isBlank) || request.roles.toSet().size != request.roles.size ||
            (build != null && build.target != request.target)) {
            return runFailure("run.selection", "Choose a destination and build for the selected target and roles.")
        }
        return when (val result = sdk.resolve(request)) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val plan = result.value
                val output = plan.resolvedBuild
                if (plan.request != request || plan.destination.id != request.destinationId ||
                    (output != null && output.target != request.target) ||
                    (build != null && output != build)) {
                    runFailure("run.plan-mismatch", "The resolved plan differs from the selected destination or build.")
                } else {
                    result
                }
            }
        }
    }

    override fun launch(plan: LaunchPlan, grant: ActionGrant): Operation<RunSession> {
        val target = plan.request.target
        if (!grant.trusted || grant != plan.request.grant || grant.action != "run" || grant.confirmation.isBlank() ||
            grant.workspace != target.workspace || grant.selectionFingerprint.isBlank() ||
            grant.selectionFingerprint != target.graphFingerprint) {
            return RunOperation.rejected(runFailure("run.unapproved", "Approve the exact run selection."))
        }
        if (plan.resolvedBuild == null) {
            return RunOperation.rejected(runFailure("run.build-required", "Select the built output before launch."))
        }
        return when (val reviewed = resolve(plan.request)) {
            is Result.Failure -> {
                RunOperation.rejected(reviewed)
            }

            is Result.Success -> {
                if (reviewed.value != plan) {
                    RunOperation.rejected(runFailure("run.plan-mismatch", "Review the updated launch plan."))
                } else {
                    RunOperation(plan, sdk.launch(plan, grant), sessions)
                }
            }
        }
    }

    override fun runAuthored(request: AuthoredRunRequest) = sdk.runAuthored(request)

    override fun status(run: RunRef): Result<RunSession> = sessions.read(run)

    override fun stop(run: RunRef): Result<Unit> =
        when (val found = sessions.read(run)) {
            is Result.Failure -> {
                if (run.sdkReview != null && run.nativeRunId != null) sdk.stop(run) else found
            }

            is Result.Success -> {
                if (found.value.phase == OperationPhase.RUNNING) {
                    sdk.stop(run)
                } else {
                    runFailure("run.inactive", "The requested run is no longer active.")
                }
            }
        }

    override fun resumeInputs(run: RunRef): Result<LaunchRequest> =
        when (val found = sessions.read(run)) {
            is Result.Failure -> {
                if (run.sdkReview != null && run.nativeRunId != null) sdk.resumeInputs(run) else found
            }

            is Result.Success -> {
                val request = found.value.launch.request
                Result.success(
                    request.copy(grant = request.grant.copy(trusted = false, confirmation = ""), restartOf = null),
                )
            }
        }
}
