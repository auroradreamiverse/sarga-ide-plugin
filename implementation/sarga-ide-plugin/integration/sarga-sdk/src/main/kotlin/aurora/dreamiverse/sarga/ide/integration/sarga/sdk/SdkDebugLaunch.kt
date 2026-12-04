package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/** Admits an interactive launch through the same SDK owner that issued the selected run review. */
internal class SdkDebugLaunch(
    private val channel: SdkConnection,
) {
    private val planning = SdkRunPlanning(channel)

    fun start(
        request: DebugLaunchRequest,
        operation: SdkOperation<DebugSnapshot>,
        accept: (SdkRunBinding, Map<String, String>, JsonNode) -> Result<DebugSnapshot>,
    ): Result<DebugSnapshot> {
        val launch = request.launch
        val approved =
            request.grant.approvesSdkAction(launch.target, "debug.launch") &&
                launch.grant.approvesSdkAction(launch.target, "run")
        if (!approved || !launch.debug || launch.restartOf != null) {
            return sdkFailure("sdk.unapproved", "Approve the exact native debugger launch and selected run.")
        }
        return when (val selected = planning.preview(launch, "interactive")) {
            is Result.Failure -> selected
            is Result.Success -> admit(selected.value, operation, accept)
        }
    }

    private fun admit(
        selected: SdkReviewedRun,
        operation: SdkOperation<DebugSnapshot>,
        accept: (SdkRunBinding, Map<String, String>, JsonNode) -> Result<DebugSnapshot>,
    ): Result<DebugSnapshot> {
        val prerequisites = selected.plan.prerequisites.filter { it.severity == "error" }
        return when {
            prerequisites.isNotEmpty() -> {
                Result.failure(prerequisites)
            }

            operation.isCancelled -> {
                sdkCancelled()
            }

            else -> {
                val review =
                    mapOf(
                        "planId" to selected.review.planId,
                        "planRevision" to selected.review.planRevision,
                        "authorizationRef" to UUID.randomUUID().toString(),
                    )
                when (
                    val admitted =
                        selected.requests.start(
                            "debug.launch",
                            mapOf(
                                "review" to review,
                                "mode" to "interactive",
                            ),
                        )
                ) {
                    is Result.Failure -> admitted
                    is Result.Success -> observe(selected, admitted.value, operation, accept)
                }
            }
        }
    }

    private fun observe(
        selected: SdkReviewedRun,
        reference: SdkIdeOperation,
        operation: SdkOperation<DebugSnapshot>,
        accept: (SdkRunBinding, Map<String, String>, JsonNode) -> Result<DebugSnapshot>,
    ): Result<DebugSnapshot> {
        operation.cancelThrough(reference::cancel)
        val terminal =
            reference.observe { event ->
                operation.publish(
                    "configuration",
                    OperationPhase.RUNNING,
                    diagnostics = sdkIdeDiagnostics(event),
                )
            }
        operation
            .ideFailure(terminal, "sdk.debug-launch", "Sarga ended debugger launch without a stop or diagnostic.")
            ?.let { return it }
        val session = terminal.required("result")
        require(sdkIdeText(session, "ownerGeneration") == selected.review.hostGeneration) {
            "Sarga returned a configuration stop from a different SDK owner."
        }
        val binding = session.required("binding")
        var retained = false
        try {
            val run = runRef(selected, reference.id, operation.id, binding)
            val selectedRun = SdkRunBinding(channel, run, run.nativeBinding?.worldId)
            require(
                sdkIdeText(session, "mode") == "interactive" &&
                    session.path("capabilities").path("configurationStop").booleanValue() &&
                    session.hasNonNull("snapshot"),
            ) { "Sarga did not return the configuration stop for the reviewed debugger launch." }
            val accepted = accept(selectedRun, selectedRun.binding(), session)
            if (accepted is Result.Success) {
                channel.nativeRuns.launched.record(run, selected)
                retained = true
            }
            return accepted
        } finally {
            if (!retained) stopUnadoptedRun(selected, reference.id, binding, operation)
        }
    }

    private fun stopUnadoptedRun(
        selected: SdkReviewedRun,
        launchOperationId: String,
        binding: JsonNode,
        operation: SdkOperation<DebugSnapshot>,
    ) {
        val cleanup =
            runCatching {
                selected.requests.stopRun(
                    sdkIdeText(binding, "runId"),
                    selected.role,
                    launchOperationId,
                    binding.path("processRef").textValue(),
                )
            }.getOrElse { failure ->
                sdkFailure(
                    "sdk.debug-launch-stop",
                    failure.message ?: "Sarga could not stop the rejected debugger launch.",
                )
            }
        if (cleanup is Result.Failure) {
            operation.publish("configuration", OperationPhase.RUNNING, diagnostics = cleanup.diagnostics)
        }
    }

    private fun runRef(
        selected: SdkReviewedRun,
        nativeOperation: String,
        operation: String,
        record: JsonNode,
    ): RunRef {
        val destination = sdkIdeText(record, "destinationId")
        val reviewed = selected.plan.destination.id
        val desktop = reviewed == "local-desktop" && destination in nativeDesktopDestinations
        require(destination == reviewed || desktop) { "Sarga started the debugger on another destination." }
        return RunRef(
            operation,
            requireNotNull(selected.plan.resolvedBuild),
            selected.plan.destination.id,
            selected.role,
            sdkIdeText(record, "processRef"),
            sdkIdeText(record, "runId"),
            nativeOperation,
            selected.entry,
            selected.review,
            SdkRuntimeBinding(
                sdkIdeText(record, "buildFingerprint"),
                destination,
                sdkIdeText(record, "roleId"),
                record.path("worldId").textValue(),
            ),
        )
    }

    private companion object {
        private val nativeDesktopDestinations = setOf("desktop-editor-play", "desktop-standalone", "desktop-packaged")
    }
}
