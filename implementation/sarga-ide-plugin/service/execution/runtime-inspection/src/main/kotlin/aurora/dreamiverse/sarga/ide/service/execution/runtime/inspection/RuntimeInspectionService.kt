package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeInsightsPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.reviewFingerprint

class RuntimeInspectionService(private val sdk: SdkInspectionAccess) : RuntimeInspectionPort {
    private val comparison = CaptureComparator()

    override fun insightsPlan(ref: ArtefactRef) = sdk.insightsPlan(ref)

    override fun openInsights(plan: RuntimeInsightsPlan, grant: ActionGrant) = sdk.openInsights(plan, grant)

    override fun inspect(query: InspectionQuery): Result<RuntimeObservation> {
        if (!valid(query)) return inspectionFailure("inspection.selection", "Choose an exact run and observation scope.")
        return when (val result = sdk.inspect(query)) {
            is Result.Failure -> result
            is Result.Success -> {
                val observation = result.value
                if (observation.run != query.run || (query.world != null && observation.world != query.world) ||
                    (query.entity != null && observation.entity != query.entity) || observation.mode.isBlank() ||
                    observation.sequence < 0 || (query.observedAt != null && observation.sequence != query.observedAt)) {
                    inspectionFailure("inspection.observation-mismatch", "The returned observation does not match the selected run and scope.")
                } else {
                    result
                }
            }
        }
    }

    override fun capture(request: CaptureRequest): Operation<RuntimeCapture> {
        val live = valid(request.query) && request.query.recordedReceiptId == null
        if (!live || request.kind.isBlank() || request.duration?.isPositive == false) {
            return CaptureOperation.rejected(inspectionFailure("inspection.capture-selection", "Choose a capture kind and valid run scope."))
        }
        val target = request.query.run.build.target
        if (target == null || !authorized(request.grant, request.query.run, "inspection.capture", request.reviewFingerprint(target))) {
            return CaptureOperation.rejected(inspectionFailure("inspection.unapproved", "Approve the capture for the selected run."))
        }
        return CaptureOperation(sdk.capture(request), request)
    }

    override fun compare(before: RuntimeCapture, after: RuntimeCapture): Result<ComparisonView> = comparison.compare(before, after)

    override fun openNative(run: RunRef, tool: String, grant: ActionGrant): Result<Uri> {
        if (!validRun(run) || tool.isBlank() || !authorized(grant, run, "inspection.open-native")) {
            return inspectionFailure("inspection.unapproved", "Approve the native tool for the selected run.")
        }
        return when (val result = sdk.openNative(run, tool, grant)) {
            is Result.Failure -> result
            is Result.Success -> if (result.value.isAbsolute) result
            else inspectionFailure("inspection.handoff", "The SDK returned an invalid native tool location.")
        }
    }

    private fun valid(query: InspectionQuery): Boolean =
        validRun(query.run) && query.world?.isBlank() != true && query.entity?.isBlank() != true &&
            query.topics.none(String::isBlank) && query.observedAt?.let { it >= 0 } != false &&
            query.recordedReceiptId?.isBlank() != true

    private fun authorized(grant: ActionGrant, run: RunRef, action: String, revision: String? = null): Boolean {
        val target = run.build.target ?: return false
        return grant.trusted && grant.action == action && grant.workspace == target.workspace &&
            grant.confirmation.isNotBlank() && grant.selectionFingerprint.isNotBlank() &&
            grant.selectionFingerprint == (revision ?: target.graphFingerprint)
    }
}
