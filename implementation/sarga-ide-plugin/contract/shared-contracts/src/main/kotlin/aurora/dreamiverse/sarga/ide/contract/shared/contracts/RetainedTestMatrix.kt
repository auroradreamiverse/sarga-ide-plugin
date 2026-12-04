package aurora.dreamiverse.sarga.ide.contract.shared.contracts

data class TestMatrixQuery(
    val matrixReceipt: ArtefactRef,
    val cellId: String? = null,
    val retryPlan: Boolean = false,
    val cursor: String? = null,
    val limit: Int = 50,
)

data class TestRetryReview(val planId: String, val planRevision: String)
data class SavedTestAttempt(val id: String, val operationId: String, val status: String,
    val evidence: List<ArtefactRef>, val diagnostics: List<Diagnostic>)
data class SavedTestCell(val id: String, val suite: String, val caseId: String, val roleId: String,
    val destinationId: String, val attempts: List<SavedTestAttempt>, val retryEligible: Boolean)

data class RetainedTestMatrix(
    val matrixId: String,
    val selectionRevision: String,
    val matrixReceipt: ArtefactRef,
    val buildReceiptId: String,
    val buildDigest: String,
    val toolchainId: String,
    val toolchainRevision: String,
    val roleIds: List<String>,
    val destinationIds: List<String>,
    val mode: String,
    val cells: List<SavedTestCell>,
    val next: String?,
    val retryPlan: TestRetryReview?,
    val retryPrerequisites: List<Diagnostic>,
)

interface RetainedTestAccess {
    fun openMatrix(query: TestMatrixQuery): Result<RetainedTestMatrix> =
        Result.failure(listOf(Diagnostic("testing.matrix-unavailable", "error", "Saved test matrices are unavailable.", null, null, null)))
}
