package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeDeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Path

/** Submits one reviewed SDK plan and reconciles the receipt using its original delivery key. */
internal class SdkDeliverySubmission(
    private val channel: SdkConnection,
) {
    private val saved = SdkSavedReceipts(channel)

    fun submit(
        plan: DeliveryPlan,
        grant: ActionGrant,
    ): Operation<DeliveryReceipt> =
        SdkOperation("delivery.submit") {
            val target = plan.request.target
            val review = plan.native
            if (review == null || !grant.approvesSdkAction(target, "delivery.submit", plan.approvalFingerprint)) {
                return@SdkOperation sdkFailure("delivery.unapproved", "Approve the exact SDK delivery plan.")
            }
            val scope =
                saved.scope(target) ?: return@SdkOperation channel.unsupported("approved platform delivery submission")
            val requests = channel.ideAt(scope.root).projectRequests(scope.target)
            val key = key(plan)
            if (isCancelled) return@SdkOperation sdkCancelled()
            val payload =
                mapOf(
                    "review" to
                        mapOf(
                            "planId" to review.id,
                            "planRevision" to plan.fingerprint,
                            "authorizationRef" to plan.approvalFingerprint,
                        ),
                    "idempotencyKey" to key,
                )
            when (val start = requests.start("delivery.submit", payload)) {
                is Result.Failure -> start
                is Result.Success -> observe(this, plan, key, requests, start.value)
            }
        }

    @Suppress("TooGenericExceptionCaught")
    fun status(receipt: DeliveryReceipt): Result<DeliveryReceipt> {
        val pin = receipt.native
        val plan = receipt.plan
        return try {
            when {
                plan.native == null || pin == null -> {
                    missingReceipt()
                }

                pin.id.isBlank() || pin.idempotencyKey != key(plan) -> {
                    missingReceipt()
                }

                plan.request.target.workspace.root != channel.workspace.root -> {
                    sdkFailure("delivery.target", "Select the original workspace of the delivery receipt.")
                }

                else -> {
                    val activeTarget = plan.request.target.copy(workspace = channel.workspace)
                    val scope = saved.scope(activeTarget)
                    if (scope == null) {
                        channel.unsupported("platform delivery status")
                    } else {
                        status(channel.ideAt(scope.root).projectRequests(scope.target), receipt, pin)
                    }
                }
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.delivery", failure, "The selected SDK could not read delivery status.")
        }
    }

    private fun missingReceipt() =
        sdkFailure("delivery.receipt", "Select a receipt from the original SDK delivery review.")

    private fun key(plan: DeliveryPlan) = "ide-${plan.approvalFingerprint}"

    private fun observe(
        operation: SdkOperation<DeliveryReceipt>,
        plan: DeliveryPlan,
        key: String,
        requests: SdkIdeRequests,
        native: SdkIdeOperation,
    ): Result<DeliveryReceipt> {
        operation.cancelThrough(native::cancel)
        val terminal =
            native.observe { record ->
                operation.publish(
                    sdkIdeText(record, "stageId"),
                    OperationPhase.RUNNING,
                    diagnostics = sdkIdeDiagnostics(record),
                )
            }
        val diagnostics = sdkIdeDiagnostics(terminal)
        val receipt = terminal.get("result")?.takeUnless(JsonNode::isNull)?.let { decode(plan, key, it) }
        if (receipt == null) {
            val message = "The SDK returned no confirmed delivery receipt."
            return operation.ideFailure(terminal, "delivery.receipt", message)
                ?: sdkFailure("delivery.receipt", message)
        }
        val observed =
            when (val state = status(requests, receipt, checkNotNull(receipt.native))) {
                is Result.Failure -> {
                    receipt.copy(
                        diagnostics = (receipt.diagnostics + state.diagnostics + diagnostics).distinct(),
                    )
                }

                is Result.Success -> {
                    state.value.copy(
                        diagnostics = (receipt.diagnostics + state.value.diagnostics + diagnostics).distinct(),
                    )
                }
            }
        val result = Result.success(observed)
        val phase =
            when (observed.status) {
                "cancelled" -> OperationPhase.CANCELLED
                "rejected", "unknown" -> OperationPhase.FAILED
                else -> OperationPhase.COMPLETED
            }
        operation.finishNative(phase, result, observed.evidence, observed.diagnostics)
        return result
    }

    @Suppress("TooGenericExceptionCaught")
    private fun status(
        requests: SdkIdeRequests,
        receipt: DeliveryReceipt,
        pin: NativeDeliveryReceipt,
    ): Result<DeliveryReceipt> =
        try {
            val payload = mapOf("receiptId" to pin.id, "idempotencyKey" to pin.idempotencyKey)
            when (val answer = requests.query("delivery.status", payload)) {
                is Result.Failure -> {
                    answer
                }

                is Result.Success -> {
                    val current = decode(receipt.plan, pin.idempotencyKey, answer.value)
                    require(current.native?.id == pin.id) { "Sarga reported status for a different delivery receipt." }
                    Result.success(current)
                }
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.delivery", failure, "The selected SDK could not read delivery status.")
        }

    fun decode(
        plan: DeliveryPlan,
        key: String,
        record: JsonNode,
    ): DeliveryReceipt {
        val id = sdkIdeText(record, "receiptId")
        val review = checkNotNull(plan.native)
        require(
            sdkIdeText(record, "idempotencyKey") == key && sdkIdeText(record, "providerId") == plan.channel.kind &&
                sdkIdeText(record, "planId") == review.id &&
                sdkIdeText(record, "planRevision") == plan.fingerprint && record.deliveryPackages() == review.packages,
        ) { "Sarga returned a receipt for a different delivery review." }
        val destination = if (record.hasNonNull("destination")) URI(sdkIdeText(record, "destination")) else null
        require(destination == null || destination.isAbsolute) { "Sarga returned a relative delivery receipt URI." }
        if (plan.channel.kind == "local") {
            val directory = Path.of(checkNotNull(plan.channel.destination))
            val output = Path.of(checkNotNull(destination))
            require(output.parent == directory && output.fileName.toString() == id) {
                "Sarga returned a local receipt outside the approved export directory."
            }
        }
        val state = sdkIdeText(record, "status")
        val providerReceipt = record.path("providerReceiptId").textValue()
        require(
            state in states && (!record.hasNonNull("providerReceiptId") || !providerReceipt.isNullOrBlank()) &&
                (plan.channel.kind != "local" || state != "published" || providerReceipt != null),
        ) {
            "Sarga returned an invalid delivery status."
        }
        return DeliveryReceipt(
            plan,
            state,
            null,
            plan.request.outputs,
            sdkIdeDiagnostics(record),
            NativeDeliveryReceipt(id, key, providerReceipt, destination),
        )
    }

    private companion object {
        val states =
            setOf("prepared", "submitted", "underReview", "accepted", "published", "rejected", "cancelled", "unknown")
    }
}
