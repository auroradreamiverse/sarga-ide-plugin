package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeInsightsPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkInspectionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.reviewFingerprint

/** Routes checkpoint inspection and reviewed capture to the installed SDK. */
internal class SdkNativeInspection(
    private val channel: SdkConnection,
) : SdkInspectionAccess {
    private val insights = SdkRuntimeInsights(channel)

    override fun insightsPlan(ref: ArtefactRef) = insights.plan(ref)

    override fun openInsights(plan: RuntimeInsightsPlan, grant: ActionGrant) = insights.open(plan, grant)

    @Suppress("TooGenericExceptionCaught")
    override fun inspect(query: InspectionQuery): Result<RuntimeObservation> =
        if (supports(query.run)) {
            try {
                inspectNative(query)
            } catch (failure: Exception) {
                sdkFailure("sdk.runtime-inspection", failure)
            }
        } else {
            channel.unsupported("live runtime inspection")
        }

    override fun capture(request: CaptureRequest): Operation<RuntimeCapture> =
        SdkOperation("capture") {
            val query = request.query
            val target = query.run.build.target
            when {
                target == null || !request.grant.approvesSdkAction(target, "inspection.capture", request.reviewFingerprint(target)) -> {
                    sdkFailure("sdk.unapproved", "Approve the runtime capture for the selected run.")
                }

                !supports(query.run) -> {
                    channel.unsupported("runtime captures")
                }

                request.duration != null || query.recordedReceiptId != null -> {
                    sdkFailure(
                        "sdk.runtime-capture-kind",
                        "Choose an instantaneous capture from a runtime checkpoint.",
                    )
                }

                !request.hasReview() -> {
                    sdkFailure(
                        "sdk.runtime-capture-review",
                        "Review the exact checkpoint before saving evidence.",
                    )
                }

                else -> {
                    captureReviewed(request, this)
                }
            }
        }

    private fun captureReviewed(
        request: CaptureRequest,
        operation: SdkOperation<RuntimeCapture>,
    ): Result<RuntimeCapture> {
        val query = request.query
        val selected = SdkRunBinding(channel, query.run, query.world)
        val reviewed = checkNotNull(request.reviewedObservation)
        return when (val live = SdkRuntimeObservation(selected).read(query)) {
            is Result.Failure -> {
                live
            }

            is Result.Success -> {
                when {
                    live.value.copy(
                        availability = reviewed.availability, captureKinds = reviewed.captureKinds,
                        captureReviewRevisions = reviewed.captureReviewRevisions,
                    ) != reviewed || live.value.captureReviewRevisions[request.kind] != reviewed.captureReviewRevisions[request.kind] -> {
                        sdkFailure("sdk.runtime-capture-review", "The reviewed runtime checkpoint changed.")
                    }

                    request.kind !in live.value.captureKinds -> {
                        sdkFailure(
                            "sdk.runtime-capture-kind",
                            "The selected runtime does not support ${request.kind} capture.",
                        )
                    }

                    else -> {
                        SdkRuntimeCapture(channel, selected).capture(live.value, request.kind, request.grant.confirmation, operation)
                    }
                }
            }
        }
    }

    override fun openNative(
        run: RunRef,
        tool: String,
        grant: ActionGrant,
    ): Result<Uri> = channel.unsupported("opening a native runtime inspector")

    private fun inspectNative(query: InspectionQuery): Result<RuntimeObservation> {
        val selected = SdkRunBinding(channel, query.run, query.world)
        val requests =
            if (query.recordedReceiptId == null) {
                selected.requests
            } else {
                channel.ideAt(selected.scope.root).projectRequests(selected.scope.target)
            }
        return SdkRuntimeObservation(selected, requests).read(query)
    }

    private fun supports(run: RunRef): Boolean = run.sdkReview != null && "ide" in channel.commands
}

private fun CaptureRequest.hasReview(): Boolean =
    reviewedObservation?.let { observed ->
        observed.mode == "live" && observed.matches(query) && observed.hasSettings() &&
            (observed.observation == null || kind in observed.captureReviewRevisions)
    } == true

private fun RuntimeObservation.matches(query: InspectionQuery): Boolean =
    run == query.run && sequence == query.observedAt &&
        (query.world == null || world == query.world) && entity == query.entity

private fun RuntimeObservation.hasSettings(): Boolean {
    val evidence =
        mapOf(
            "buildDigest" to run.build.identity,
            "destinationId" to run.destinationId,
            "profileId" to profile,
        )
    return !revision.isNullOrBlank() && !profile.isNullOrBlank() &&
        evidence.all { (key, value) -> settings[key] == value }
}
