package aurora.dreamiverse.sarga.ide.service.delivery.distribution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DistributionPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDeliveryAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

class DistributionService(private val sdk: SdkDeliveryAccess) : DistributionPort {
    private val preflight = DeliveryPreflight()

    override fun channels(target: TargetRef): Result<List<DeliveryChannel>> = when (val result = sdk.channels(target)) {
        is Result.Failure -> if (result.diagnostics.isNotEmpty() && result.diagnostics.all { it.code == "sdk.unsupported" }) {
            Result.success(listOf(localReview(target)))
        } else result
        is Result.Success -> {
            val available = result.value
            if (available.distinctBy { it.id }.size != available.size ||
                available.any { it.id == LOCAL_REVIEW || !preflight.channel(it, target) }) {
                deliveryFailure("delivery.channel-scope", "The returned channels do not match the selected target.")
            } else {
                Result.success(available + localReview(target))
            }
        }
    }

    override fun prepare(request: DeliveryRequest): Result<DeliveryPlan> {
        if (!preflight.selection(request)) {
            return deliveryFailure("delivery.selection", "Choose exact package receipts and a channel for this target.")
        }
        if (request.channelId == LOCAL_REVIEW) {
            if (request.outputs.any { it.uri.scheme != "file" }) {
                return deliveryFailure("delivery.package-location", "Local review requires saved workspace package files.")
            }
            val verified = preflight.verifyLocalOutputs(request)
            if (verified is Result.Failure) return verified
            val note = deliveryDiagnostic(
                "delivery.review-only", "Package fingerprints verified. Local review does not submit to a provider.", "info",
            )
            return preflight.review(request, DeliveryPlan(request, localReview(request.target), "local-review-v1", listOf(note)))
        }
        return when (val result = sdk.prepare(request)) {
            is Result.Failure -> result
            is Result.Success -> preflight.review(request, result.value)
        }
    }

    override fun submit(plan: DeliveryPlan, grant: ActionGrant): Operation<DeliveryReceipt> {
        val approval = preflight.approve(plan, grant)
        if (approval is Result.Failure) return DeliveryOperation.rejected(approval)
        val current = prepare(plan.request)
        if (current is Result.Failure) return DeliveryOperation.rejected(current)
        if ((current as Result.Success).value != plan) {
            return DeliveryOperation.rejected(
                deliveryFailure("delivery.plan-changed", "Review the updated delivery plan before submitting it."),
            )
        }
        return DeliveryOperation(sdk.submit(plan, grant), plan, preflight)
    }

    override fun status(receipt: DeliveryReceipt): Result<DeliveryReceipt> {
        val plan = receipt.plan
        val reviewed = preflight.review(plan.request, plan)
        if (reviewed is Result.Failure) return reviewed
        return if ((reviewed as Result.Success).value != plan || plan.native == null || receipt.native == null) {
            deliveryFailure("delivery.receipt", "Select a retained receipt from the original SDK delivery.")
        } else {
            when (val current = sdk.status(receipt)) {
                is Result.Failure -> current
                is Result.Success -> preflight.identify(plan, current.value)
            }
        }
    }

    private fun localReview(target: TargetRef): DeliveryChannel = DeliveryChannel(
        LOCAL_REVIEW, "local-review", "Review saved packages", target,
        CapabilitySet(
            setOf("review"),
            mapOf("submit" to deliveryDiagnostic("delivery.read-only", "Local review has no submission action.", "info")),
            "local-review-v1",
        ),
    )

    private companion object {
        const val LOCAL_REVIEW = "local-package-review"
    }
}
