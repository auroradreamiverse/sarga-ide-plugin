package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InstallReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import java.util.UUID

/** Owns the retained SDK plans and the exact native bindings used by run controls. */
internal class SdkNativeRuns(
    private val channel: SdkConnection,
) {
    private val planning = SdkRunPlanning(channel)
    private val reviewed = linkedMapOf<LaunchRequest, SdkReviewedRun>()
    private val runs = linkedMapOf<RunRef, SdkReviewedRun>()

    fun destinations(query: RunDestinationQuery): Result<List<RunDestination>> =
        sdkRunResult { planning.destinations(query) }

    fun resolve(request: LaunchRequest): Result<LaunchPlan> =
        sdkRunResult {
            if (request.build == null) {
                val selection =
                    RunDestinationQuery(request.target, entry = request.entry, role = request.roles.singleOrNull())
                when (val options = planning.destinations(selection)) {
                    is Result.Failure -> {
                        options
                    }

                    is Result.Success -> {
                        val destination = options.value.singleOrNull { it.id == request.destinationId }
                        if (destination == null) {
                            channel.unsupported("the requested run destination")
                        } else {
                            val info =
                                sdkDiagnostic("sdk.run-build-required", "Select the exact SDK build before launch.")
                            val diagnostics = destination.prerequisites + info.copy(severity = "info")
                            Result.success(LaunchPlan(request, destination, null, diagnostics))
                        }
                    }
                }
            } else {
                synchronized(reviewed) { reviewed[request] }?.let { return@sdkRunResult Result.success(it.plan) }
                when (val prepared = planning.preview(request)) {
                    is Result.Failure -> prepared
                    is Result.Success -> Result.success(retain(prepared.value).plan)
                }
            }
        }

    fun launch(
        plan: LaunchPlan,
        grant: ActionGrant,
    ): Operation<RunSession> =
        SdkOperation("run") {
            sdkRunResult {
                if (grant != plan.request.grant || !grant.approvesSdkAction(plan.request.target, "run")) {
                    return@sdkRunResult sdkFailure("sdk.unapproved", "Approve the exact Sarga run selection.")
                }
                val retained = consume(plan)
                when (val verified = planning.recheckDestination(retained)) {
                    is Result.Failure -> return@sdkRunResult verified
                    is Result.Success -> Unit
                }
                if (isCancelled) return@sdkRunResult sdkCancelled()
                val review =
                    mapOf(
                        "planId" to retained.review.planId,
                        "planRevision" to retained.review.planRevision,
                        "authorizationRef" to UUID.randomUUID().toString(),
                    )
                val installed =
                    when (val install = SdkRunInstallation(retained).prepare(review, this)) {
                        is Result.Failure -> return@sdkRunResult install
                        is Result.Success -> install.value
                    }
                if (isCancelled) return@sdkRunResult sdkCancelled()
                when (val accepted = start(retained, review, installed)) {
                    is Result.Failure -> accepted
                    is Result.Success -> observe(retained, accepted.value, this, installed)
                }
            }
        }

    fun stop(run: RunRef): Result<Unit> =
        sdkRunResult {
            val retained = find(run)
            when (val reply = retained.requests.query("run.control", nativeRunControl(run, "stop"))) {
                is Result.Failure -> {
                    reply
                }

                is Result.Success -> {
                    require(
                        sdkIdeText(reply.value, "runId") == run.nativeRunId &&
                            sdkIdeText(reply.value, "roleId") == run.role,
                    ) { "Sarga acknowledged a different run control request." }
                    Result.success(Unit)
                }
            }
        }

    fun inputs(run: RunRef): Result<LaunchRequest> =
        sdkRunResult {
            val request = find(run).plan.request
            Result.success(
                request.copy(grant = request.grant.copy(trusted = false, confirmation = ""), restartOf = null),
            )
        }

    fun clear() {
        synchronized(reviewed) { reviewed.clear() }
        synchronized(runs) { runs.clear() }
    }

    private fun start(
        retained: SdkReviewedRun,
        review: Map<String, String>,
        installation: InstallReceipt?,
    ): Result<SdkIdeOperation> {
        val previous = retained.plan.request.restartOf
        if (previous == null) {
            val payload =
                mapOf("review" to review) +
                    listOfNotNull(installation?.receiptId?.let { "installReceiptId" to it })
            return retained.requests.start("run.launch", payload)
        }
        val original = find(previous)
        require(
            original.plan.resolvedBuild == retained.plan.resolvedBuild &&
                original.plan.destination == retained.plan.destination &&
                original.entry == retained.entry && original.role == retained.role,
        ) { "Restart requires the original build, destination, entry and role." }
        val payload = nativeRunControl(previous, "restart") + ("review" to review)
        return when (val reply = retained.requests.query("run.control", payload)) {
            is Result.Failure -> reply
            is Result.Success -> Result.success(retained.requests.bindOperation(reply.value.required("operation")))
        }
    }

    private fun observe(
        retained: SdkReviewedRun,
        reference: SdkIdeOperation,
        operation: SdkOperation<RunSession>,
        installation: InstallReceipt?,
    ): Result<RunSession> =
        when (
            val result =
                sdkRunResult {
                    SdkRunEvents(channel, retained, reference, operation, installation).observe { role ->
                        synchronized(runs) {
                            runs.keys.removeIf { it.nativeRunId == role.nativeRunId && it.role == role.role }
                            runs[role] = retained
                            if (runs.size > RETAINED) runs.remove(runs.keys.first())
                        }
                    }
                }
        ) {
            is Result.Success -> {
                result
            }

            is Result.Failure -> {
                operation.finishNative(OperationPhase.FAILED, result, emptyList(), result.diagnostics)
                result
            }
        }

    private fun retain(value: SdkReviewedRun): SdkReviewedRun =
        synchronized(reviewed) {
            reviewed.getOrPut(value.plan.request) { value }.also {
                if (reviewed.size > RETAINED) reviewed.remove(reviewed.keys.first())
            }
        }

    private fun consume(plan: LaunchPlan): SdkReviewedRun =
        synchronized(reviewed) {
            val retained = reviewed[plan.request]
            require(retained != null && retained.plan == plan && plan.prerequisites.none { it.severity == "error" }) {
                "Review the current SDK launch plan before applying it."
            }
            reviewed.remove(plan.request)
            retained
        }

    private fun find(run: RunRef): SdkReviewedRun =
        synchronized(runs) { requireNotNull(runs[run]) { "Select the exact recorded SDK run and role." } }

    private companion object {
        const val RETAINED = 64

        @Suppress("TooGenericExceptionCaught")
        inline fun <T> sdkRunResult(run: () -> Result<T>): Result<T> =
            try {
                run()
            } catch (failure: Exception) {
                sdkFailure("sdk.run-review", failure)
            }
    }
}

private fun nativeRunControl(
    run: RunRef,
    action: String,
): Map<String, String> = mapOf("runId" to checkNotNull(run.nativeRunId), "roleId" to run.role, "action" to action)
