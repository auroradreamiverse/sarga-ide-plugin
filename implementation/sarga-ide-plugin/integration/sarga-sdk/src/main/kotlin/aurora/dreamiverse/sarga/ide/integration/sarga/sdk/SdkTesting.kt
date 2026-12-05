package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RetainedTestCell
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

    fun discover(
        target: TargetRef,
        build: ArtefactRef? = null,
    ) = catalogue.discover(target, build)

    fun retained(matrix: ArtefactRef): Result<List<TestCaseResult>> = readMatrix(matrix, SdkRetainedTests::open)

    fun retainedCell(
        matrix: ArtefactRef,
        cellId: String,
    ): Result<RetainedTestCell> = readMatrix(matrix) { receipt -> openCell(receipt, cellId) }

    @Suppress("TooGenericExceptionCaught")
    private fun <T> readMatrix(
        matrix: ArtefactRef,
        read: SdkRetainedTests.(ArtefactRef) -> Result<T>,
    ): Result<T> =
        try {
            val target = checkNotNull(matrix.target)
            val scope = saved.scope(target)
            if (scope == null || matrix.receiptId == null) {
                channel.unsupported("retained test matrix")
            } else {
                when (val checked = saved.open(scope, matrix)) {
                    is Result.Failure -> {
                        checked
                    }

                    is Result.Success -> {
                        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
                        val retained = checked.value
                        val operation = retained.ref.nativeOperationId ?: retained.metadata.getValue("operationId")
                        SdkRetainedTests(
                            saved,
                            catalogue,
                            requests,
                            scope,
                        ).read(retained.ref.copy(nativeOperationId = operation))
                    }
                }
            }
        } catch (failure: Exception) {
            sdkFailure("testing.matrix", failure, "The selected Sarga SDK could not reopen the retained test matrix.")
        }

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
                retryCell(requests, request, previous, selection)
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
        request: TestRunRequest,
        previous: TestCaseResult,
        selection: ReviewedTestMatrix,
    ): Result<SdkIdeOperation> {
        val prior = previous.native
        val archive = prior?.matrixReceipt
        return when {
            prior == null || previous.status !in retryable -> {
                sdkFailure("testing.retry", "Review the retained failed or interrupted SDK cell.")
            }

            !matchesSelectedCell(request, previous) ||
                prior.selectionRevision != selection.revision || prior.mode != selection.mode -> {
                sdkFailure("TEST_RETRY_SELECTION_CHANGED", "Review the original build and exact eligible test cell.")
            }

            archive != null -> {
                SdkRetainedTestRetry(requests).start(previous, selection, prior, archive)
            }

            else -> {
                requests.start(
                    "tests.retry",
                    mapOf(
                        "matrixId" to prior.matrixId,
                        "cellId" to prior.cellId,
                        "selectionRevision" to prior.selectionRevision,
                        "review" to testReview(prior.matrixId, prior.selectionRevision),
                    ),
                )
            }
        }
    }

    private fun matchesSelectedCell(
        request: TestRunRequest,
        previous: TestCaseResult,
    ): Boolean =
        request.cases.singleOrNull() == previous.test &&
            request.destinations.singleOrNull()?.id == previous.destination.id &&
            request.build == previous.build

    private companion object {
        val retryable = setOf("failed", "cancelled")
    }
}

internal data class ReviewedTestMatrix(
    val build: ArtefactRef,
    val revision: String,
    val roles: List<String>,
    val mode: String,
    val choices: List<NativeTestChoice>,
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
            "choiceIds" to choices.map { it.choiceId },
        )
}

internal fun testReview(
    id: String,
    revision: String,
): Map<String, String> =
    mapOf("planId" to id, "planRevision" to revision, "authorizationRef" to UUID.randomUUID().toString())
