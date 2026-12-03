package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode

/** Selects a declared action and forwards its SDK-owned lifecycle. */
internal class SdkNativeBuild(
    private val channel: SdkConnection,
) {
    private val catalogue = SdkBuildCatalogue()

    fun supports(request: BuildRequest): Boolean = "ide" in channel.commands && request.profile != null

    fun actions(target: TargetRef): Result<List<BuildAction>> =
        if ("ide" in channel.commands) {
            val scope = SdkBuildScope.resolve(target)
            val requests = channel.ideAt(scope.root).buildCatalogueRequests(scope.target)
            catalogue.list(requests, target, scope.root)
        } else {
            Result.success(emptyList())
        }

    fun check(request: BuildRequest): Result<List<Diagnostic>> {
        val scope = SdkBuildScope.resolve(request.target)
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (val action = action(requests, scope, request)) {
            is Result.Failure -> action
            is Result.Success -> Result.success(action.value.prerequisites)
        }
    }

    fun run(
        request: BuildRequest,
        operation: SdkOperation<BuildOutput>,
    ): Result<BuildOutput> {
        val scope = SdkBuildScope.resolve(request.target)
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        return when (val listed = action(requests, scope, request)) {
            is Result.Failure -> listed
            is Result.Success -> start(requests, listed.value, request, scope, operation)
        }
    }

    private fun start(
        requests: SdkIdeRequests,
        action: BuildAction,
        request: BuildRequest,
        scope: SdkBuildScope,
        operation: SdkOperation<BuildOutput>,
    ): Result<BuildOutput> {
        val payload =
            mapOf(
                "actionId" to action.id,
                "variantId" to action.variant,
                "roleIds" to action.roles,
                "platform" to action.platform,
                "abi" to action.architecture,
                "profileId" to action.profile,
                "inputRevision" to action.inputRevision,
            )
        return when {
            action.prerequisites.isNotEmpty() -> {
                Result.failure(action.prerequisites)
            }

            operation.isCancelled -> {
                sdkCancelled()
            }

            else -> {
                when (val admitted = requests.start("build.start", payload)) {
                    is Result.Failure -> admitted
                    is Result.Success -> observe(admitted.value, request, scope, operation)
                }
            }
        }
    }

    private fun action(
        requests: SdkIdeRequests,
        scope: SdkBuildScope,
        request: BuildRequest,
    ): Result<BuildAction> =
        when (val listed = catalogue.list(requests, request.target, scope.root, request.variant)) {
            is Result.Failure -> {
                listed
            }

            is Result.Success -> {
                val declared = request.declaredAction
                val selected =
                    listed.value.singleOrNull { candidate ->
                        val exact =
                            if (declared !=
                                null
                            ) {
                                candidate == declared
                            } else {
                                candidate.roles == listOf(request.role)
                            }
                        exact && candidate.matches(request)
                    }
                when {
                    selected != null -> {
                        Result.success(selected)
                    }

                    declared != null -> {
                        sdkFailure(
                            "sdk.build-selection-stale",
                            "Refresh and approve the current SDK build action.",
                        )
                    }

                    else -> {
                        sdkFailure(
                            "sdk.build-selection",
                            "Select an available SDK action for this exact build configuration.",
                        )
                    }
                }
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private fun observe(
        reference: SdkIdeOperation,
        request: BuildRequest,
        scope: SdkBuildScope,
        operation: SdkOperation<BuildOutput>,
    ): Result<BuildOutput> {
        val receipts = SdkBuildReceipts(channel, request, scope, operation.id, reference.id)
        operation.cancelThrough(reference::cancel)
        return try {
            val terminal = reference.observe { event -> publish(operation, receipts, event, request.action) }
            receipts.record(terminal)
            val diagnostics = sdkIdeDiagnostics(terminal)
            when (sdkIdeText(terminal, "status")) {
                "ok" -> {
                    val result = Result.success(receipts.result(terminal.required("result"), diagnostics))
                    result.also { operation.finishNative(OperationPhase.COMPLETED, it, receipts.outputs, diagnostics) }
                }

                "cancelled" -> {
                    fail(operation, receipts, OperationPhase.CANCELLED, diagnostics)
                }

                else -> {
                    fail(operation, receipts, OperationPhase.FAILED, diagnostics)
                }
            }
        } catch (failure: Exception) {
            val diagnostics = listOf(sdkDiagnostic("sdk.ide-observe", failure.message ?: failure.javaClass.simpleName))
            val result = Result.failure(diagnostics)
            operation.finishNative(OperationPhase.FAILED, result, receipts.outputs, diagnostics)
            result
        }
    }

    private fun publish(
        operation: SdkOperation<BuildOutput>,
        receipts: SdkBuildReceipts,
        event: JsonNode,
        action: String,
    ) {
        val state =
            when (val native = sdkIdeText(event, "state")) {
                "started" -> OperationPhase.RUNNING
                "completed" -> OperationPhase.COMPLETED
                "reused" -> OperationPhase.REUSED
                "unexecuted", "skipped" -> OperationPhase.SKIPPED
                "failed" -> OperationPhase.FAILED
                "cancelled" -> OperationPhase.CANCELLED
                else -> error("Sarga returned unknown build stage state $native.")
            }
        operation.publish(
            event.path("stageId").textValue() ?: action,
            state,
            outputs = receipts.record(event),
            diagnostics = sdkIdeDiagnostics(event),
            progress = progress(event.path("progress")),
        )
    }

    private fun progress(record: JsonNode): Int? {
        val total = record.path("total")
        if (total.isMissingNode) return null
        val completed = record.path("completed")
        require(
            total.isIntegralNumber && total.longValue() > 0 && completed.isIntegralNumber &&
                completed.longValue() in 0..total.longValue(),
        ) { "Sarga returned invalid build progress." }
        return (completed.doubleValue() / total.doubleValue() * PERCENT_SCALE).toInt()
    }

    private fun fail(
        operation: SdkOperation<BuildOutput>,
        receipts: SdkBuildReceipts,
        phase: OperationPhase,
        diagnostics: List<Diagnostic>,
    ): Result<BuildOutput> {
        require(diagnostics.isNotEmpty()) { "Sarga returned no diagnostic for the build failure." }
        val result = Result.failure(diagnostics)
        operation.finishNative(phase, result, receipts.outputs, diagnostics)
        return result
    }

    private companion object {
        const val PERCENT_SCALE = 100
    }
}
