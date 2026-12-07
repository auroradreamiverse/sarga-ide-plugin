package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Retains the outcome, observed destination, role and original evidence for a case. */
data class TestCaseResult(
    val test: TestCaseRef,
    val run: RunRef?,
    val destination: RunDestination,
    val status: String,
    val duration: Duration?,
    val diagnostics: List<Diagnostic>,
    val evidence: List<ArtefactRef>,
    val taskPhase: OperationPhase? = null,
    val build: ArtefactRef? = null,
    /** Attribution and evidence for a cell run by the SDK. */
    val native: NativeTestCell? = null,
)

/**
 * A verified result and the SDK's eligibility decision for a retry of that cell.
 *
 * @property result The projected result of the exact selected cell.
 * @property retryEligible Whether the SDK can currently retry that cell.
 */
data class RetainedTestCell(
    val result: TestCaseResult,
    val retryEligible: Boolean,
)
