package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeInspectionPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkInspectionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

/** Reviews runtime observations, saved captures and native tool handoffs for the selected run. */
class RuntimeInspectionService(
    private val sdk: SdkInspectionAccess,
) : RuntimeInspectionPort {
    private val comparison = CaptureComparator()

    override fun inspect(query: InspectionQuery): Result<RuntimeObservation> {
        if (!valid(
                query,
            )
        ) {
            return inspectionFailure("inspection.selection", "Choose an exact run and observation scope.")
        }
        return when (val result = sdk.inspect(query)) {
            is Result.Failure -> result
            is Result.Success -> reviewObservation(query, result.value)
        }
    }

    override fun capture(request: CaptureRequest): Operation<RuntimeCapture> {
        val live = valid(request.query) && request.query.recordedReceiptId == null
        if (!live || request.kind.isBlank() || request.duration?.isPositive == false) {
            return CaptureOperation.rejected(
                inspectionFailure("inspection.capture-selection", "Choose a capture kind and valid run scope."),
            )
        }
        if (!authorized(request.grant, request.query.run, "inspection.capture")) {
            return CaptureOperation.rejected(
                inspectionFailure("inspection.unapproved", "Approve the capture for the selected run."),
            )
        }
        return CaptureOperation(sdk.capture(request), request)
    }

    override fun compare(
        before: RuntimeCapture,
        after: RuntimeCapture,
    ): Result<ComparisonView> {
        val result = comparison.compare(before, after)
        if (result is Result.Failure || !canReadGameTrace(before) || !canReadGameTrace(after)) return result
        val compared = (result as Result.Success).value
        val first = reopenTrace(before)
        val second = reopenTrace(after)
        return Result.success(
            compared.copy(
                diagnostics = compared.diagnostics + traceDiagnostics(first) + traceDiagnostics(second),
                beforeRuntime = (first as? Result.Success)?.value,
                afterRuntime = (second as? Result.Success)?.value,
            ),
        )
    }

    private fun canReadGameTrace(capture: RuntimeCapture): Boolean =
        capture.artefact.format == "sarga-runtime-trace" && capture.artefact.receiptId != null &&
            capture.run.nativeBinding?.worldId != null

    private fun reopenTrace(capture: RuntimeCapture): Result<RuntimeObservation> =
        inspect(
            InspectionQuery(
                capture.run,
                capture.world,
                capture.entity,
                comparisonTopics,
                capture.observationSequence,
                capture.artefact.receiptId,
                recordedReceiptDigest = capture.artefact.identity,
            ),
        )

    private fun traceDiagnostics(result: Result<RuntimeObservation>) =
        (result as? Result.Failure)?.diagnostics.orEmpty()

    override fun openNative(
        run: RunRef,
        tool: String,
        grant: ActionGrant,
    ): Result<Uri> {
        if (!validRun(run) || tool.isBlank() || !authorized(grant, run, "inspection.open-native")) {
            return inspectionFailure("inspection.unapproved", "Approve the native tool for the selected run.")
        }
        return when (val result = sdk.openNative(run, tool, grant)) {
            is Result.Failure -> result
            is Result.Success -> reviewNativeLocation(result.value)
        }
    }

    override fun openSavedInsights(
        ref: ArtefactRef,
        grant: ActionGrant,
    ): Result<Uri> {
        val approved = grant.trusted && grant.action == "inspection.open-native" && grant.confirmation.isNotBlank()
        val sameReceipt = grant.workspace == ref.target?.workspace && grant.selectionFingerprint == ref.identity
        if (!approved || !sameReceipt || ref.format != "sarga-unreal-insights") {
            return inspectionFailure("inspection.unapproved", "Approve an exact saved Insights trace.")
        }
        return when (val opened = sdk.openSavedInsights(ref, grant)) {
            is Result.Failure -> opened
            is Result.Success -> reviewNativeLocation(opened.value)
        }
    }

    private fun valid(query: InspectionQuery): Boolean =
        validRun(query.run) && query.world?.isBlank() != true && query.entity?.isBlank() != true &&
            query.topics.none(String::isBlank) && query.observedAt?.let { it >= 0 } != false &&
            query.recordedReceiptId?.isBlank() != true && validCaptureFrame(query)

    private fun validCaptureFrame(query: InspectionQuery): Boolean =
        (query.captureFrame?.let { it >= 0 && query.recordedReceiptId == null } ?: true) &&
            (query.recordedReceiptDigest?.let { it.isNotBlank() && query.recordedReceiptId != null } ?: true)

    private fun authorized(
        grant: ActionGrant,
        run: RunRef,
        action: String,
    ): Boolean {
        val target = run.build.target ?: return false
        return grant.trusted && grant.action == action && grant.workspace == target.workspace &&
            grant.confirmation.isNotBlank() && grant.selectionFingerprint.isNotBlank() &&
            grant.selectionFingerprint == target.graphFingerprint
    }

    private companion object {
        val comparisonTopics = setOf("world", "entity", "visual", "gameplay", "replication", "source")
    }
}

internal fun reviewObservation(
    query: InspectionQuery,
    observation: RuntimeObservation,
): Result<RuntimeObservation> {
    val currentRun = observation.run == query.run && observation.mode.isNotBlank() && observation.sequence >= 0
    val sameWorld = query.world == null || query.world == observation.world
    val sameEntity = query.entity == null || query.entity == observation.entity
    val sameSequence = query.observedAt == null || query.observedAt == observation.sequence
    val sameScope = sameWorld && sameEntity && sameSequence
    if (!currentRun || !sameScope) {
        return inspectionFailure(
            "inspection.observation-mismatch",
            "The returned observation does not match the selected run and scope.",
        )
    }
    return Result.success(observation)
}

internal fun reviewNativeLocation(location: Uri): Result<Uri> =
    if (location.isAbsolute) {
        Result.success(location)
    } else {
        inspectionFailure("inspection.handoff", "The SDK returned an invalid native tool location.")
    }
