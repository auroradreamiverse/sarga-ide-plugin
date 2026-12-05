package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies the SDK host and reviewed build for attaching from a separate editor process.
 *
 * @property hostSession The SDK CLI IDE session name.
 * @property hostGeneration Identifies the owning SDK host instance.
 * @property sdkRevision The exact SDK source revision reported at start.
 * @property graphRevision The selected project declaration digest.
 * @property planId The plan retained by the SDK for the run.
 * @property planRevision The exact native plan revision.
 * @property buildFingerprint The SDK fingerprint for debugger and runtime attribution.
 */
data class SdkRunReview(
    val hostSession: String,
    val hostGeneration: String,
    val sdkRevision: String,
    val graphRevision: String,
    val planId: String,
    val planRevision: String,
    val buildFingerprint: String,
)
