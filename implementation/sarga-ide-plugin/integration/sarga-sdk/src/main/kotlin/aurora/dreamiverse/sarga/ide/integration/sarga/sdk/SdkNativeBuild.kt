package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode

/** Selects a declared action and forwards its SDK-owned lifecycle. */
internal class SdkNativeBuild(
    private val channel: SdkConnection,
) {
    fun supports(request: BuildRequest): Boolean = "ide" in channel.commands && request.profile != null

    fun check(request: BuildRequest): Result<List<Diagnostic>> =
        when (val action = action(channel.ide.projectRequests(request.target), request)) {
            is Result.Failure -> action
            is Result.Success -> Result.success(sdkIdeDiagnostics(action.value, "prerequisites"))
        }

    fun run(
        request: BuildRequest,
        operation: SdkOperation<BuildOutput>,
    ): Result<BuildOutput> {
        val requests = channel.ide.projectRequests(request.target)
        return when (val listed = action(requests, request)) {
            is Result.Failure -> listed
            is Result.Success -> start(requests, listed.value, request, operation)
        }
    }

    private fun start(
        requests: SdkIdeRequests,
        action: JsonNode,
        request: BuildRequest,
        operation: SdkOperation<BuildOutput>,
    ): Result<BuildOutput> {
        val prerequisites = sdkIdeDiagnostics(action, "prerequisites")
        val payload = selectionFields.associateWith { sdkIdeText(action, it) } + ("roleIds" to listOf(request.role))
        return when {
            prerequisites.isNotEmpty() -> {
                Result.failure(prerequisites)
            }

            operation.isCancelled -> {
                sdkCancelled()
            }

            else -> {
                when (val admitted = requests.start("build.start", payload)) {
                    is Result.Failure -> admitted
                    is Result.Success -> observe(admitted.value, request, operation)
                }
            }
        }
    }

    private fun action(
        requests: SdkIdeRequests,
        request: BuildRequest,
    ): Result<JsonNode> {
        var cursor: String? = null
        val cursors = mutableSetOf<String>()
        val candidates = mutableListOf<JsonNode>()
        do {
            val payload = mapOf("variantId" to request.variant) + listOfNotNull(cursor?.let { "cursor" to it })
            when (val reply = requests.query("build.actions.list", payload)) {
                is Result.Failure -> {
                    return reply
                }

                is Result.Success -> {
                    val items = reply.value.required("items")
                    require(items.isArray) { "Sarga returned an invalid build action list." }
                    candidates += items.filter { matches(request, it) }
                    cursor = reply.value.path("nextCursor").textValue()
                    require(cursor == null || cursors.add(cursor)) { "Sarga repeated a build action cursor." }
                }
            }
        } while (cursor != null)
        return candidates.singleOrNull()?.let { Result.success(it) }
            ?: sdkFailure("sdk.build-selection", "Select an available SDK action for this exact build configuration.")
    }

    private fun matches(
        request: BuildRequest,
        action: JsonNode,
    ): Boolean =
        sdkIdeText(action, "actionId") == request.action &&
            sdkIdeText(action, "variantId") == request.variant &&
            sdkIdeText(action, "platform") == request.platform &&
            sdkIdeText(action, "abi") == request.architecture &&
            sdkIdeText(action, "profileId") == request.profile &&
            action.path("roleIds").map(JsonNode::textValue) == listOf(request.role)

    @Suppress("TooGenericExceptionCaught")
    private fun observe(
        reference: SdkIdeOperation,
        request: BuildRequest,
        operation: SdkOperation<BuildOutput>,
    ): Result<BuildOutput> {
        val receipts = SdkBuildReceipts(channel, request, operation.id, reference.id)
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
        val selectionFields = listOf("actionId", "variantId", "platform", "abi", "profileId", "inputRevision")
    }
}
