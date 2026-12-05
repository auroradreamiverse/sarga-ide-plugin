package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Pins an exact test combination offered by the native SDK.
 *
 * @property choiceId SDK identity sent back during test approval.
 * @property suiteId Native suite that owns the case.
 * @property caseId Selected native test case.
 * @property toolchainId Toolchain advertised for this cell.
 * @property toolchainRevision Revision pin for the toolchain.
 * @property roleIds Exact roles for this cell.
 * @property destinationId Exact destination for this cell.
 * @property destinationKind Reported device, simulator or desktop destination kind.
 * @property evidenceMode SDK evidence mode for the combination.
 * @property platform Destination platform.
 * @property abi Destination ABI.
 * @property build Build constraints including any exact retained receipt.
 * @property availability Availability reported for this choice.
 * @property prerequisites Diagnostics to resolve before selecting the cell.
 */
data class NativeTestChoice(
    val choiceId: String,
    val suiteId: String,
    val caseId: String,
    val toolchainId: String,
    val toolchainRevision: String,
    val roleIds: List<String>,
    val destinationId: String,
    val destinationKind: String,
    val evidenceMode: String,
    val platform: String,
    val abi: String,
    val build: NativeTestChoiceBuild,
    val availability: String,
    val prerequisites: List<Diagnostic>,
)

/**
 * Describes the build required by an offered test cell.
 *
 * @property format Build format accepted for the cell.
 * @property receiptId Exact build receipt when one is already selected.
 * @property digest Expected bytes of the selected build.
 */
data class NativeTestChoiceBuild(
    val format: String,
    val receiptId: String?,
    val digest: String?,
)
