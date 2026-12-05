package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies the actual build, destination and role of a running process.
 *
 * @property nativeRunId SDK-owned run identifier used by run controls.
 * @property nativeOperationId SDK operation owning the launch events.
 * @property entryId Entry identifier selected from the SDK build receipt.
 * @property sdkReview The SDK review and owner used to attach from another editor process.
 * @property nativeBinding The provider's exact runtime identity when supplied by the SDK.
 */
data class RunRef(
    val id: String,
    val build: ArtefactRef,
    val destinationId: String,
    val role: String,
    val processId: String,
    val nativeRunId: String? = null,
    val nativeOperationId: String? = null,
    val entryId: String? = null,
    val sdkReview: SdkRunReview? = null,
    val nativeBinding: SdkRuntimeBinding? = null,
)

/**
 * Identifies the native provider's selection for the process in the enclosing run.
 *
 * @property buildFingerprint Fingerprint used by the native debugger for this build.
 * @property destinationId Runtime destination reported by the provider.
 * @property roleId Native role running on the destination.
 * @property worldId Provider world identifier, when reported.
 */
data class SdkRuntimeBinding(
    val buildFingerprint: String,
    val destinationId: String,
    val roleId: String,
    val worldId: String? = null,
)
