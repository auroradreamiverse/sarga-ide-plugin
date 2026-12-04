package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** SDK identity and reports for a single matrix cell. */
data class NativeTestCell(
    /** Native operation identity of the matrix. */
    val matrixId: String,
    /** Native identity of this case, destination and role selection. */
    val cellId: String,
    /** Version of the build-bound case catalogue. */
    val selectionRevision: String,
    /** Runtime role selected in the test matrix. */
    val roleId: String,
    /** Evidence mode used for this attempt. */
    val mode: String,
    /** Original matrix when the SDK retries a retained cell. */
    val retryOf: String?,
    /** Individual assertions returned by the native test provider. */
    val assertions: List<NativeTestAssertion>,
    /** Native log files within this cell's retained receipt. */
    val logs: List<Uri>,
    val matrixReceipt: ArtefactRef? = null,
    val retainedReview: TestRetryReview? = null,
)

/** Result of one reported assertion. */
data class NativeTestAssertion(
    /** Assertion identity from the test report. */
    val id: String,
    /** Whether the assertion passed. */
    val passed: Boolean,
    /** Original assertion message, if provided. */
    val message: String?,
    val source: String? = null,
    val line: Int? = null,
)
