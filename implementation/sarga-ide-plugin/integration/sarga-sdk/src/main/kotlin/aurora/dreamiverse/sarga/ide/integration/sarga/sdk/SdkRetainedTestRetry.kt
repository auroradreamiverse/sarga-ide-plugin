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
        val attempt = cell.items("attempts").last().required("outcome")
        require(
            sdkIdeText(cell, "cellId") == prior.cellId &&
                cell.path("retryEligible").booleanValue() &&
                sdkIdeText(attempt, "suiteId") == previous.test.suite &&
                sdkIdeText(attempt, "caseId") == previous.test.id &&
                sdkIdeText(attempt, "roleId") == prior.roleId &&
                sdkIdeText(attempt, "destinationId") == previous.destination.id &&
                sdkIdeText(attempt, "status") == previous.status,
        ) { "Sarga reviewed a different cell or a newer attempt." }
        return matrix.required("retryPlan")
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
