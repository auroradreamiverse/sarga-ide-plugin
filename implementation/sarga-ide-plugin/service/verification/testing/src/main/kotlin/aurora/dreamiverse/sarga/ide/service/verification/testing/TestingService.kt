package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RetainedTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkTestAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestingPort

/** Discovers tests, reopens saved results and invokes approved test selections. */
@Suppress("TooManyFunctions") // Implements the test discovery, result and execution port.
class TestingService(
    private val sdk: SdkTestAccess,
    gradle: GradleAccess,
) : TestingPort {
    private val reports = TestResults()
    private val gradleTests = GradleTestRoute(gradle)

    override fun discover(target: TargetRef): Result<List<TestCaseRef>> {
        val native = sdk.discover(target)
        val gradle = gradleTests.discover(target)
        if (native is Result.Failure && !allowsFallback(native, "PROJECT_DECLARATIONS_REQUIRED")) return native
        if (native is Result.Failure && gradle is Result.Failure) {
            return Result.failure(native.diagnostics + gradle.diagnostics)
        }
        val choices = (native as? Result.Success)?.value.orEmpty() + (gradle as? Result.Success)?.value.orEmpty()
        if (choices.any { !validCase(it) || it.target != target } ||
            choices.distinctBy { it.suite to it.id }.size != choices.size) {
            return testFailure("testing.discovery", "The returned test cases do not match the selected target.")
        }
        return Result.success(choices)
    }

    override fun discoverBuild(selection: TestBuildSelection): Result<List<TestCaseRef>> {
        val build = selection.build
        val target = selection.target
        return if (!validReceipt(build) || build.target != target || build.receiptId == null) {
            testFailure("testing.build", "Choose a retained test build for this target.")
        } else {
            sdk.discoverBuild(selection)
        }
    }

    override fun retainedTests(matrix: ArtefactRef): Result<List<TestCaseResult>> =
        if (validMatrix(matrix)) {
            sdk.retainedTests(matrix)
        } else {
            testFailure("testing.matrix", "Choose a retained SDK test matrix.")
        }

    override fun retainedTestCell(
        matrix: ArtefactRef,
        cellId: String,
    ): Result<RetainedTestCell> =
        if (validMatrix(matrix) && cellId.isNotBlank()) {
            sdk.retainedTestCell(matrix, cellId)
        } else {
            testFailure("testing.matrix", "Choose an exact cell in a retained SDK test matrix.")
        }

    override fun run(request: TestRunRequest): Operation<TestRunResult> {
        val first =
            request.cases.firstOrNull() ?: return TestOperation.rejected(
                testFailure("testing.selection", "Choose at least one test case."),
            )
        val target = first.target
        if (!approved(request.grant, target)) return unapproved()
        if (!validRequest(request, target)) {
            return TestOperation.rejected(
                testFailure(
                    "testing.selection",
                    "Choose test cases, build and destinations from the same project selection.",
                ),
            )
        }
        if (request.cases.any { it.gradleTask != null }) return gradleTests.run(request)
        if (request.destinations.isEmpty()) {
            return TestOperation.rejected(
                testFailure("testing.destination", "Choose the destination for each native test run."),
            )
        }
        return TestOperation(sdk.run(request), request, reports)
    }

    override fun rerun(
        result: TestCaseResult,
        grant: ActionGrant,
    ): Operation<TestRunResult> =
        when (val retry = reports.retry(result, grant)) {
            is Result.Failure -> {
                TestOperation.rejected(retry)
            }

            is Result.Success -> {
                if (result.native == null) {
                    run(retry.value)
                } else if (!approved(grant, result.test.target)) {
                    unapproved()
                } else {
                    TestOperation(sdk.retry(retry.value, result), retry.value, reports)
                }
            }
        }

    private fun approved(
        grant: ActionGrant,
        target: TargetRef,
    ): Boolean =
        grant.trusted && grant.action == "testing.run" && grant.workspace == target.workspace &&
            grant.confirmation.isNotBlank() && grant.selectionFingerprint.isNotBlank() &&
            grant.selectionFingerprint == target.graphFingerprint

    private fun unapproved() =
        TestOperation.rejected(testFailure("testing.unapproved", "Approve the exact test action."))

    override fun compare(request: ResultComparison): Result<ComparisonView> {
        if (!validReceipt(request.before) || !validReceipt(request.after) || request.kind.isBlank()) {
            return testFailure("testing.comparison", "Choose two attributable comparison receipts.")
        }
        return when (val result = sdk.compare(request)) {
            is Result.Failure -> if (allowsFallback(result)) reports.compare(request) else result
            is Result.Success -> if (result.value.before == request.before && result.value.after == request.after) result
                else testFailure("testing.comparison", "The returned comparison refers to a different result revision.")
        }
    }

    private fun validRequest(request: TestRunRequest, target: TargetRef): Boolean =
        request.cases.distinctBy { Triple(it.target, it.suite, it.id) }.size == request.cases.size &&
            request.cases.all { validCase(it) && it.target.workspace == target.workspace &&
                it.target.graphFingerprint == target.graphFingerprint && it.target.sdk == target.sdk &&
                it.target.dialect == target.dialect } &&
            request.build?.let { validReceipt(it) && it.target?.workspace == target.workspace } != false &&
            request.destinations.distinctBy { it.id }.size == request.destinations.size &&
            request.destinations.all { it.id.isNotBlank() && it.platform.isNotBlank() && it.kind.isNotBlank() }

    private fun validCase(case: TestCaseRef): Boolean =
        case.id.isNotBlank() && case.suite.isNotBlank() && case.roles.none(String::isBlank) &&
            case.roles.distinct().size == case.roles.size

    private fun allowsFallback(
        failure: Result.Failure,
        additionalCode: String? = null,
    ): Boolean =
        failure.diagnostics.isNotEmpty() &&
            failure.diagnostics.all { it.code == "sdk.unsupported" || it.code == additionalCode }
}

private fun validMatrix(matrix: ArtefactRef): Boolean =
    validReceipt(matrix) && matrix.format == "sarga-test-matrix" && matrix.receiptId != null
