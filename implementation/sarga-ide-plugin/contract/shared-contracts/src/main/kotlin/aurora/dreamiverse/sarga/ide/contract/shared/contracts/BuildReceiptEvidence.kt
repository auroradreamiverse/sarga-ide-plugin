package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Provenance from the native SDK build receipt. */
data class BuildReceiptEvidence(
    /** Native stage that published this receipt. */
    val stageId: String,
    /** Toolchain identifier from the reviewed build action. */
    val toolchain: String,
    /** Version of the SDK artifact format. */
    val formatVersion: Int,
    /** Authored source references supplied by the SDK. */
    val sources: List<Uri>,
    /** Retained input receipts that contributed to this output. */
    val inputReceiptIds: List<String>,
    /** Whether the native receipt covers an owned directory. */
    val directory: Boolean,
    /** Cook or package details when the receipt describes a native build report. */
    val report: NativeBuildReport? = null,
)
