package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult

private val incomplete = setOf("skipped", "cancelled", "not-run", "unreported", "observed")
private val statuses = incomplete + setOf("passed", "failed")
private val retryable = incomplete + "failed"
private val comparisonKinds = setOf("test", "build", "package", "performance")

internal class TestResults {
    fun reconcile(
        request: TestRunRequest,
        result: TestRunResult,
    ): Result<TestRunResult> {
        val cells = result.cases.map { Triple(it.test, it.destination.id, it.native?.roleId ?: it.run?.role) }
        return if (result.id.isNotBlank() && result.request == request && cells.distinct().size == cells.size &&
            result.cases.all { verifies(it, request) }
        ) {
            Result.success(result)
        } else {
            testFailure(
                "testing.result-mismatch",
                "The returned test records do not match the selected cases and destinations.",
            )
        }
    }

    private fun verifies(
        case: TestCaseResult,
        request: TestRunRequest,
    ): Boolean =
        case.test in request.cases &&
            case.destination in request.destinations &&
            case.status in statuses &&
            case.duration?.isNegative != true &&
            verifyBuild(case, request) &&
            verifyRun(case, request) &&
            case.evidence.all { validReceipt(it) && it.target?.workspace == case.test.target.workspace }

    private fun verifyBuild(
        case: TestCaseResult,
        request: TestRunRequest,
    ): Boolean {
        val build = case.build ?: case.run?.build
        return (build == null || (validReceipt(build) && build.target?.workspace == case.test.target.workspace)) &&
            (request.build == null || build == request.build || (build == null && case.status in incomplete))
    }

    private fun verifyRun(
        case: TestCaseResult,
        request: TestRunRequest,
    ): Boolean {
        val run = case.run
        val native = case.native
        val sameRun =
            run == null || (
                run.id.isNotBlank() && run.destinationId == case.destination.id && run.role.isNotBlank() &&
                    (case.test.roles.isEmpty() || run.role in case.test.roles) && run.build == (case.build ?: run.build)
            )
        return sameRun && (
            native == null ||
                (native.roleId in case.test.roles && (request.roleIds.isEmpty() || native.roleId in request.roleIds))
        )
    }

    fun retry(
        result: TestCaseResult,
        grant: ActionGrant,
    ): Result<TestRunRequest> {
        val build = result.build ?: result.run?.build
        val native = result.native
        return when {
            result.status !in retryable || result.destination.id.isBlank() || result.test.id.isBlank() -> {
                testFailure("testing.retry", "Choose a failed, interrupted or unreported test result.")
            }

            build != null && (!validReceipt(build) || build.target?.workspace != result.test.target.workspace) -> {
                testFailure("testing.retry-build", "The original test build receipt is unavailable.")
            }

            else -> {
                Result.success(
                    TestRunRequest(
                        listOf(result.test),
                        build,
                        listOf(result.destination),
                        grant,
                        native?.mode,
                        listOfNotNull(native?.roleId),
                        listOfNotNull(
                            native?.choice?.choiceId?.takeIf { id ->
                                result.test.native
                                    ?.cellChoices
                                    .orEmpty()
                                    .any { it.choiceId == id }
                            },
                        ),
                    ),
                )
            }
        }
    }

    fun compare(request: ResultComparison): Result<ComparisonView> {
        val before = request.before
        val after = request.after
        if (!validReceipt(before) || !validReceipt(after) || request.kind !in comparisonKinds) {
            return testFailure(
                "testing.comparison",
                "Choose two attributable test, build, package or performance receipts.",
            )
        }
        val changes = linkedMapOf<String, String>()

        fun compare(
            property: String,
            left: Any?,
            right: Any?,
        ) {
            if (left != right) changes[property] = "${left ?: "unreported"} → ${right ?: "unreported"}"
        }
        compare("project", before.target?.workspace?.root, after.target?.workspace?.root)
        compare("module", before.target?.module, after.target?.module)
        compare("target", before.target?.target, after.target?.target)
        compare("uri", before.uri, after.uri)
        compare("format", before.format, after.format)
        compare("content", before.identity, after.identity)
        compare("producer", before.producer, after.producer)
        val diagnostic =
            testDiagnostic(
                "testing.receipt-comparison",
                "The saved receipts expose metadata. Native assertions, hardware settings and timings require a typed report.",
                "info",
            )
        return Result.success(ComparisonView(before, after, changes, listOf(diagnostic)))
    }
}

internal fun validReceipt(ref: ArtefactRef): Boolean =
    ref.target != null && ref.uri.isAbsolute && ref.identity.isNotBlank() && ref.format.isNotBlank()

internal fun testDiagnostic(code: String, message: String, severity: String = "error") =
    Diagnostic(code, severity, message, null, null, null)

internal fun testFailure(code: String, message: String) = Result.Failure(listOf(testDiagnostic(code, message)))
