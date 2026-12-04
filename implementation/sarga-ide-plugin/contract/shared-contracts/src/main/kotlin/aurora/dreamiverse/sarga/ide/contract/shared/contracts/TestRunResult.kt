package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Groups reported case outcomes and produced evidence for one operation. */
data class TestRunResult(
    val id: String,
    val request: TestRunRequest,
    val cases: List<TestCaseResult>,
    val diagnostics: List<Diagnostic>,
    val matrixReceipt: ArtefactRef? = null,
)
