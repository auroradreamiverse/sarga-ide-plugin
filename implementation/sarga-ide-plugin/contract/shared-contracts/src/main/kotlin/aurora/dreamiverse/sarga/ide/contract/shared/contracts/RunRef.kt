package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies the actual build, destination and role of a running process.
 *
 * @property nativeRunId SDK-owned run identifier used by run controls.
 * @property nativeOperationId SDK operation owning the launch events.
 * @property entryId Entry identifier selected from the SDK build receipt.
 * @property sdkReview The SDK review and owner used to attach from another editor process.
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
)
