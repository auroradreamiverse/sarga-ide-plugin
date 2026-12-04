package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkInspectionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

/** Routes checkpoint inspection and reviewed capture to the installed SDK. */
internal class SdkNativeInspection(
    private val channel: SdkConnection,
) : SdkInspectionAccess {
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
                target == null || !request.grant.approvesSdkAction(target, "inspection.capture") -> {
                    sdkFailure("sdk.unapproved", "Approve the runtime capture for the selected run.")
                }

                !supports(query.run) -> {
                    channel.unsupported("runtime captures")
                }

                request.duration != null || query.recordedReceiptId != null -> {
                    sdkFailure(
                        "sdk.runtime-capture-kind",
                        "Choose an instantaneous capture from a live runtime checkpoint.",
                    )
                }

                !request.hasReview() -> {
                    sdkFailure(
                        "sdk.runtime-capture-review",
                        "Review the exact live checkpoint before saving evidence.",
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
        val reviewed = checkNotNull(request.reviewedObservation)
        val query = request.query
        val chosen = reviewed.captureOptions.singleOrNull { it.id == request.kind }
        val revisions = reviewed.captureReviewRevisions
        val hasOptionReview =
            revisions == null || (chosen?.reviewRevision != null && !revisions[request.kind].isNullOrBlank())
        return when {
            chosen != null && chosen.frame == query.captureFrame && chosen.prerequisites.isNotEmpty() -> {
                Result.failure(chosen.prerequisites)
            }

            request.kind !in reviewed.captureKinds || chosen?.frame != query.captureFrame || !hasOptionReview -> {
                sdkFailure(
                    "sdk.runtime-capture-kind",
                    "The selected runtime does not support ${request.kind} capture.",
                )
            }

            else -> {
                val selected = SdkRunBinding(channel, query.run, query.world)
                SdkRuntimeCapture(channel, selected).capture(reviewed, request.kind, operation)
            }
        }
    }

    override fun openNative(
        run: RunRef,
        tool: String,
        grant: ActionGrant,
    ): Result<Uri> = channel.unsupported("opening a native runtime inspector")

    override fun openSavedInsights(
        ref: ArtefactRef,
        grant: ActionGrant,
    ): Result<Uri> {
        val target = ref.target
        val approved = target?.let { grant.approvesSdkAction(it, "inspection.open-native", ref.identity) } == true
        if (!approved || target?.workspace != channel.workspace) {
            return sdkFailure("sdk.unapproved", "Approve the exact saved Insights trace.")
        }
        return runCatching { SdkRuntimeInsights(channel, ref).open() }.getOrElse {
            sdkFailure("sdk.runtime-insights", it.message ?: it.javaClass.simpleName)
        }
    }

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
        observed.mode == "live" && observed.matches(query) && observed.hasSettings()
    } == true

private fun RuntimeObservation.matches(query: InspectionQuery): Boolean =
    run == query.run && sequence == query.observedAt &&
        (query.world == null || world == query.world) && entity == query.entity &&
        (query.captureFrame == null || captureOptions.any { it.frame == query.captureFrame })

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
