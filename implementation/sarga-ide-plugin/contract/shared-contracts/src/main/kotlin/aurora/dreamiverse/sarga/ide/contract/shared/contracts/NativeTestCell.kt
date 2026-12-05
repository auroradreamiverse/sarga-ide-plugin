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
    /** Verified SDK matrix receipt used to review a retry after the IDE host restarts. */
    val matrixReceipt: ArtefactRef? = null,
    /** Build-bound toolchain, role and destination of this cell when reported by the SDK. */
    val choice: NativeTestChoice? = null,
)

/** Result of one reported assertion. */
data class NativeTestAssertion(
    /** Assertion identity from the test report. */
    val id: String,
    /** Whether the assertion passed. */
    val passed: Boolean,
    /** Original assertion message, if provided. */
    val message: String?,
)
