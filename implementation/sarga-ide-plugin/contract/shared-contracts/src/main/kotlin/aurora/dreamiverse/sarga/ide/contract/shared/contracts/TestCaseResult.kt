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
