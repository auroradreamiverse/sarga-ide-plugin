package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Associates every launched role with one selected build, destination and operation.
 *
 * @property readiness The reported SDK readiness state, when available.
 * @property outputs Published runtime artefacts.
 * @property installReceiptId The SDK installation receipt bound to this run, when reported.
 * @property nativeState The SDK launch state, independent of world readiness.
 */
data class RunSession(
    val id: String,
    val launch: LaunchPlan,
    val roles: List<RunRef>,
    val phase: OperationPhase,
    val logs: List<ArtefactRef>,
    val liveLogs: List<Uri> = emptyList(),
    val readiness: String? = null,
    val outputs: List<ArtefactRef> = emptyList(),
    val installReceiptId: String? = null,
    val nativeState: String? = null,
    /** Verified installation evidence, when separately reported by the runtime. */
    val installation: InstallReceipt? = null,
)
