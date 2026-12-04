package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode

/** Keeps the admission fields immutable for both observation and cancellation. */
internal class SdkIdeOperation(
    private val requests: SdkIdeRequests,
    val id: String,
    hostGeneration: String,
    admittedRevision: String,
) {
    private val payload =
        mapOf(
            "operation" to
                mapOf("operationId" to id, "hostGeneration" to hostGeneration, "admittedRevision" to admittedRevision),
        )

    @Suppress("TooGenericExceptionCaught")
    fun cancel(): Result<Unit> =
        try {
            when (val reply = requests.query("operation.cancel", payload)) {
                is Result.Failure -> {
                    reply
                }

                is Result.Success -> {
                    require(
                        sdkIdeText(reply.value, "operationId") == id &&
                            reply.value.path("cancellationRequested").isBoolean,
                    ) {
                        "Sarga did not acknowledge cancellation for the requested operation."
                    }
                    Result.success(Unit)
                }
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.ide-cancel", failure)
        }

    fun observe(onEvent: (JsonNode) -> Unit): JsonNode {
        var terminal: JsonNode? = null
        var sequence = 0L
        val reply =
            requests.observe(payload) { record ->
                require(terminal == null) { "Sarga returned an IDE record after the terminal response." }
                when (sdkIdeText(record, "type")) {
                    "event" -> {
                        require(
                            sdkIdeText(record, "operationId") == id,
                        ) { "Sarga returned an unrelated operation event." }
                        val next = record.path("sequence")
                        require(next.isIntegralNumber && next.canConvertToLong() && next.longValue() == sequence + 1) {
                            "Sarga returned an out-of-order operation event."
                        }
                        sequence = next.longValue()
                        onEvent(record)
                    }

                    "terminal" -> {
                        terminal = record
                    }

                    else -> {
                        error("Sarga returned an unexpected operation record.")
                    }
                }
            }
        val completion = requireNotNull(terminal) { reply.problem() }
        val status = sdkIdeText(completion, "status")
        val identity = completion.path("operationId").textValue()
        require(identity == id || (identity == null && status != "ok")) { "Sarga ended a different operation." }
        val expected = if (status == "ok") 0 else sdkIdeFailureExit(status)
        require(reply.exitCode == expected) { "Sarga returned an inconsistent operation exit status." }
        return completion
    }
}

/** Carries the terminal phase and diagnostics for SDK operations that return no partial results. */
internal fun <T> SdkOperation<T>.ideFailure(
    terminal: JsonNode,
    code: String,
    message: String,
): Result.Failure? {
    val status = sdkIdeText(terminal, "status")
    if (status == "ok") return null
    val cancelled = status == "cancelled"
    val diagnostics =
        sdkIdeDiagnostics(terminal).ifEmpty {
            if (cancelled) {
                listOf(sdkDiagnostic(SDK_CANCELLED_CODE, "The Sarga SDK operation was cancelled."))
            } else {
                listOf(sdkDiagnostic(code, message))
            }
        }
    val failure = Result.Failure(diagnostics)
    if (cancelled) finishNative(OperationPhase.CANCELLED, failure, emptyList(), diagnostics)
    return failure
}
