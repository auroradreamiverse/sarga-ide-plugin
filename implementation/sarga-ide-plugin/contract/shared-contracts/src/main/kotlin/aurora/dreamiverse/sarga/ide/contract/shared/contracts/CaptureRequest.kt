package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects the evidence kind and exact runtime context under the action grant.
 *
 * @property reviewedObservation The exact SDK checkpoint approved for capture.
 */
data class CaptureRequest(
    val query: InspectionQuery,
    val kind: String,
    val duration: Duration?,
    val grant: ActionGrant,
    val reviewedObservation: RuntimeObservation? = null,
)

/** Legacy SDKs review live snapshots using the workspace fingerprint. */
fun CaptureRequest.reviewFingerprint(target: TargetRef): String =
    reviewedObservation?.captureReviewRevisions?.get(kind) ?: target.graphFingerprint
