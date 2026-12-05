package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import com.fasterxml.jackson.databind.JsonNode

/** Obtains a fresh SDK retry plan for a cell whose original matrix is retained on disk. */
internal class SdkRetainedTestRetry(
    private val requests: SdkIdeRequests,
) {
    fun start(
        previous: TestCaseResult,
        selection: ReviewedTestMatrix,
        prior: NativeTestCell,
        receipt: ArtefactRef,
    ): Result<SdkIdeOperation> {
        val pin = mapOf("receiptId" to checkNotNull(receipt.receiptId), "digest" to receipt.identity)
        val query = mapOf("matrixReceipt" to pin, "cellId" to prior.cellId, "retryPlan" to true)
        return when (val opened = requests.query("tests.matrices.open", query)) {
            is Result.Failure -> {
                opened
            }

            is Result.Success -> {
                val matrix = opened.value
                val prerequisites = sdkIdeDiagnostics(matrix, "retryPrerequisites")
                if (prerequisites.isNotEmpty()) {
                    Result.failure(prerequisites)
                } else {
                    val plan = retryPlan(matrix, previous, selection, prior, receipt)
                    requests.start(
                        "tests.retry",
                        mapOf(
                            "matrixId" to prior.matrixId,
                            "cellId" to prior.cellId,
                            "selectionRevision" to prior.selectionRevision,
                            "matrixReceipt" to pin,
                            "review" to testReview(sdkIdeText(plan, "planId"), sdkIdeText(plan, "planRevision")),
                        ),
                    )
                }
            }
        }
    }

    private fun retryPlan(
        matrix: JsonNode,
        previous: TestCaseResult,
        selection: ReviewedTestMatrix,
        prior: NativeTestCell,
        receipt: ArtefactRef,
    ): JsonNode {
        val archived = matrix.required("matrixReceipt")
        val original = matrix.required("originalSelection")
        val build = original.required("build")
        require(
            sdkIdeText(matrix, "matrixId") == prior.matrixId &&
                sdkIdeText(matrix, "selectionRevision") == prior.selectionRevision &&
                sdkIdeText(archived, "receiptId") == receipt.receiptId &&
                sdkIdeText(archived, "digest") == receipt.identity &&
                sdkIdeText(build, "receiptId") == selection.build.receiptId &&
                sdkIdeText(build, "digest") == selection.build.identity &&
                sdkIdeText(original, "mode") == prior.mode,
        ) { "Sarga reviewed a different saved test matrix or build." }
        verifyToolchain(original, selection)
        val cell = matrix.items("cells").single()
        val attempt = cell.items("attempts").last()
        val outcome = attempt.required("outcome")
        require(
            sdkIdeText(cell, "cellId") == prior.cellId &&
                cell.path("retryEligible").booleanValue() &&
                sdkIdeText(outcome, "suiteId") == previous.test.suite &&
                sdkIdeText(outcome, "caseId") == previous.test.id &&
                sdkIdeText(outcome, "roleId") == prior.roleId &&
                sdkIdeText(outcome, "destinationId") == previous.destination.id &&
                sdkIdeText(outcome, "status") == previous.status,
        ) { "Sarga reviewed a different cell or a newer attempt." }
        verifyAttempt(previous, attempt, outcome)
        return matrix.required("retryPlan")
    }

    private fun verifyAttempt(
        previous: TestCaseResult,
        attempt: JsonNode,
        outcome: JsonNode,
    ) {
        val receipts = outcome.items("receipts")
        if (previous.evidence.isEmpty() && receipts.isEmpty) return
        val operation = sdkIdeText(attempt, "operationId")
        val pins = receipts.associate { sdkIdeText(it, "receiptId") to sdkIdeText(it, "digest") }
        val expected = previous.evidence.associate { it.receiptId to it.identity }
        require(
            pins.size == receipts.size() && expected.size == previous.evidence.size &&
                pins == expected && previous.evidence.all { it.nativeOperationId == operation },
        ) { "Sarga reviewed different evidence for the retained attempt." }
    }

    private fun verifyToolchain(
        original: JsonNode,
        selection: ReviewedTestMatrix,
    ) {
        val choice = selection.choices.singleOrNull() ?: return
        require(
            sdkIdeText(original, "toolchainId") == choice.toolchainId &&
                sdkIdeText(original, "toolchainRevision") == choice.toolchainRevision &&
                choice.choiceId in original.strings("choiceIds"),
        ) { "Sarga reviewed a different toolchain or test choice." }
    }
}
