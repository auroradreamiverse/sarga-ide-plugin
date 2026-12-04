package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import java.util.UUID

/** Authorizes the resolved test selection against the current SDK build and catalogue. */
internal class SdkTesting(
    private val channel: SdkConnection,
) {
    private val saved = SdkSavedReceipts(channel)
    private val catalogue = SdkTestCatalogue(channel)

    fun discover(target: TargetRef, build: ArtefactRef? = null) = catalogue.discover(target, build)

    fun run(request: TestRunRequest): Operation<TestRunResult> = operation(request, null)

    fun retry(
        request: TestRunRequest,
        previous: TestCaseResult,
    ): Operation<TestRunResult> = operation(request, previous)

    private fun operation(
        request: TestRunRequest,
        previous: TestCaseResult?,
    ): Operation<TestRunResult> =
        SdkOperation("testing.run") {
            val target =
                request.cases.firstOrNull()?.target
                    ?: return@SdkOperation sdkFailure("testing.selection", "Choose a native test case.")
            val scope =
                saved.scope(target)
                    ?: return@SdkOperation channel.unsupported("native test cases and destination matrix execution")
            val build = request.build
            if (build?.receiptId == null || !request.grant.approvesSdkAction(target, "testing.run")) {
                return@SdkOperation sdkFailure(
                    "testing.review",
                    "Approve the native test selection and its retained build.",
                )
            }
            when (val current = catalogue.discover(target, build)) {
                is Result.Failure -> {
                    current
                }

                is Result.Success -> {
                    val selection =
                        reviewedTests(request, build, current.value)
                            ?: return@SdkOperation sdkFailure(
                                "testing.selection",
                                "Review the current cases, roles and destinations.",
                            )
                    execute(this, scope, request, selection, previous)
                }
            }
        }

    private fun execute(
        operation: SdkOperation<TestRunResult>,
        scope: SdkBuildScope,
        request: TestRunRequest,
        selection: ReviewedTestMatrix,
        previous: TestCaseResult?,
    ): Result<TestRunResult> {
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        if (operation.isCancelled) return sdkCancelled()
        val native =
            if (previous == null) {
                requests.start("tests.start", selection.start(request))
            } else {
                retryCell(requests, previous, selection)
            }
        return when (native) {
            is Result.Failure -> {
                native
            }

            is Result.Success -> {
                SdkTestMatrix(
                    scope,
                    request,
                    selection,
                ).observe(operation, native.value, previous?.native)
            }
        }
    }

    private fun retryCell(
        requests: SdkIdeRequests,
        previous: TestCaseResult,
        selection: ReviewedTestMatrix,
    ): Result<SdkIdeOperation> {
        val prior = previous.native
        if (prior == null || prior.selectionRevision != selection.revision || previous.status !in retryable) {
            return sdkFailure("testing.retry", "Review the retained failed or interrupted SDK cell.")
        }
        val retained = prior.retainedReview
        val matrix = prior.matrixReceipt
        if (retained != null && (matrix?.receiptId == null || matrix.target != selection.build.target)) {
            return sdkFailure("testing.retry", "Review the exact saved matrix and original test cell.")
        }
        val review = if (retained == null) testReview(prior.matrixId, prior.selectionRevision)
            else testReview(retained.planId, retained.planRevision)
        val payload = mapOf(
            "matrixId" to prior.matrixId,
            "cellId" to prior.cellId,
            "selectionRevision" to prior.selectionRevision,
            "review" to review,
        ) + if (retained == null) emptyMap() else mapOf("matrixReceipt" to
            mapOf("receiptId" to checkNotNull(matrix?.receiptId), "digest" to checkNotNull(matrix).identity))
        return requests.start("tests.retry", payload)
    }

    private companion object {
        val retryable = setOf("failed", "cancelled", "unexecuted")
    }
}

internal data class ReviewedTestMatrix(
    val build: ArtefactRef,
    val revision: String,
    val roles: List<String>,
    val mode: String,
    val choiceIds: List<String> = emptyList(),
) {
    fun start(request: TestRunRequest): Map<String, Any> =
        mapOf(
            "buildReceiptId" to checkNotNull(build.receiptId),
            "buildDigest" to build.identity,
            "caseIds" to request.cases.map { it.id },
            "roleIds" to roles,
            "destinationIds" to request.destinations.map { it.id },
            "mode" to mode,
            "settings" to emptyMap<String, String>(),
            "selectionRevision" to revision,
            "review" to testReview("test-matrix", revision),
        ) + choiceIds.takeIf { it.isNotEmpty() }?.let { mapOf("choiceIds" to it) }.orEmpty()
}

private fun testReview(
    id: String,
    revision: String,
): Map<String, String> =
    mapOf("planId" to id, "planRevision" to revision, "authorizationRef" to UUID.randomUUID().toString())
