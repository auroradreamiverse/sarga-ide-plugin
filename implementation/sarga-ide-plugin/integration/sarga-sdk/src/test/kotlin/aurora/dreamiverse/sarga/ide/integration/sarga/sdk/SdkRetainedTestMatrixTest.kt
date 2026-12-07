package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkRetainedTestMatrixTest {
    @TempDir
    lateinit var root: Path

    private lateinit var fixture: SdkDistanceTestEvidence
    private val wire get() = fixture.replay

    @BeforeEach
    fun loadTheVerifiedDistanceMatrix() {
        fixture = SdkDistanceTestEvidence(root)
    }

    @AfterEach
    fun closeWorkspaceBinding() = fixture.close()

    @Test
    fun reopensTheRealFailedCellWithoutReturningThePassingCellFromAnotherPage() {
        val cell = fixture.reopenFailedCell()
        assertEquals("incorrect-distance", cell.test.id)
        assertEquals("failed", cell.status)
        assertEquals(fixture.build, cell.build)
        val original = checkNotNull(cell.native)
        assertEquals(fixture.matrix, original.matrixReceipt)
        assertEquals(sdkIdeText(fixture.first, "matrixId"), original.matrixId)
        assertEquals(listOf(false), original.assertions.map { it.passed })
        assertEquals(sdkIdeText(fixture.first.items("cells").single(), "cellId"), original.cellId)
        assertEquals(fixture.build.nativeOperationId, cell.build?.nativeOperationId)
        assertEquals(sdkIdeText(fixture.first, "nextCursor"), sdkIdeText(wire.payload(2), "cursor"))
        assertFalse(wire.payload(1).has("cursor"))
        assertEquals(fixture.build.receiptId, sdkIdeText(wire.payload(5), "buildReceiptId"))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun opensTheExactRetainedCellAndKeepsItsPublishedEligibility(retryable: Boolean) {
        val page = if (retryable) fixture.first else fixture.next
        val id = sdkIdeText(page.items("cells").single(), "cellId")
        wire.respond("receipts.open", fixture.matrixReply)
        wire.respond("tests.matrices.open", page)
        wire.respond("receipts.open", fixture.buildReply)
        fixture.currentBuild()

        val retained = value(fixture.testing.retainedCell(fixture.matrix, id))

        assertEquals(id, retained.result.native?.cellId)
        assertEquals(fixture.build, retained.result.build)
        assertEquals(retryable, retained.retryEligible)
        assertEquals(id, sdkIdeText(wire.payload(1), "cellId"))
        assertFalse(wire.payload(1).has("cursor"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["foreign cell", "malformed eligibility", "extra cell"])
    fun refusesAnInconsistentExactCellReply(field: String) {
        val page = fixture.first
        val cell = page.items("cells").single() as ObjectNode
        val id = sdkIdeText(cell, "cellId")
        when (field) {
            "foreign cell" -> cell.put("cellId", "a-cell-from-another-run")
            "malformed eligibility" -> cell.put("retryEligible", "true")
            "extra cell" -> page.withArray("cells").add(fixture.next.items("cells").single())
        }
        wire.respond("receipts.open", fixture.matrixReply)
        wire.respond("tests.matrices.open", page)

        assertEquals("testing.matrix", failure(fixture.testing.retainedCell(fixture.matrix, id)))
        assertEquals(2L, wire.requestCount())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun preservesTheSdkDiagnosticWhenTheExactCellOrItsBuildExpires(buildExpired: Boolean) {
        val page = fixture.first
        val id = sdkIdeText(page.items("cells").single(), "cellId")
        wire.respond("receipts.open", fixture.matrixReply)
        val diagnostic =
            if (buildExpired) {
                wire.respond("tests.matrices.open", page)
                val code = "TEST_BUILD_CHANGED"
                wire.fail("receipts.open", code)
                code
            } else {
                val code = "TEST_MATRIX_STALE"
                wire.fail("tests.matrices.open", code)
                code
            }

        assertEquals(diagnostic, failure(fixture.testing.retainedCell(fixture.matrix, id)))
    }

    @Test
    fun restoresTheNativeMatrixIdentityFromTheVerifiedReceiptWhenTheEditorOnlyHasTheReceiptId() {
        fixture.archived()
        wire.respond("receipts.open", fixture.buildReply)
        fixture.currentBuild()
        val saved = fixture.matrix.copy(nativeOperationId = null)
        val reopened = value(fixture.testing.retained(saved)).single()
        assertEquals(fixture.matrix.nativeOperationId, reopened.native?.matrixId)
        assertEquals(fixture.matrix.receiptId, reopened.native?.matrixReceipt?.receiptId)
    }

    @Test
    fun reportsNoRetryableOutcomeForThePassingPage() {
        wire.respond("receipts.open", fixture.matrixReply)
        wire.respond("tests.matrices.open", fixture.next)
        assertTrue(value(fixture.testing.retained(fixture.matrix)).isEmpty())
        assertEquals(2L, wire.requestCount())
    }

    @ParameterizedTest
    @CsvSource(
        "unowned result,testing.matrix",
        "local log,sdk.unsupported",
        "receipt removed,ARTEFACT_RECEIPT_MISSING",
        "build selection replaced,TEST_BUILD_CHANGED",
    )
    fun refusesToReopenAnUnverifiableDistanceMatrixBeforeReadingItsCells(
        selection: String,
        diagnostic: String,
    ) {
        val offered =
            when (selection) {
                "unowned result" -> fixture.matrix.copy(target = null)
                "local log" -> fixture.matrix.copy(receiptId = null, nativeOperationId = null)
                else -> fixture.matrix
            }
        val expectsSdk = offered.receiptId != null && offered.target != null
        if (expectsSdk) wire.fail("receipts.open", diagnostic)

        assertEquals(diagnostic, failure(fixture.testing.retained(offered)))
        assertEquals(if (expectsSdk) 1L else 0L, wire.requestCount())
        if (expectsSdk) {
            assertEquals(fixture.matrix.receiptId, sdkIdeText(wire.payload(0), "receiptId"))
            assertEquals(fixture.matrix.identity, sdkIdeText(wire.payload(0), "expectedDigest"))
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "digest",
            "receiptId",
            "matrix",
            "revision",
            "archive operation",
            "selection",
            "duplicate",
            "numeric cursor",
            "repeated cursor",
            "eligibility",
            "attempt binding",
        ],
    )
    fun refusesChangedOrIncompleteRetainedMatrixPages(field: String) {
        val first = fixture.first
        val next = fixture.next
        when (field) {
            "digest", "receiptId" -> (next.required("matrixReceipt") as ObjectNode).put(field, "different")
            "matrix" -> next.put("matrixId", "foreign")
            "archive operation" -> (next.required("matrixReceipt") as ObjectNode).put("operationId", "foreign")
            "revision" -> next.put("selectionRevision", "foreign")
            "selection" -> (next.required("originalSelection") as ObjectNode).put("mode", "foreign")
            "duplicate" -> next.putArray("cells").add(first.items("cells").single())
            "numeric cursor" -> first.put("nextCursor", 4)
            "repeated cursor" -> next.put("nextCursor", sdkIdeText(first, "nextCursor"))
            "eligibility" -> (next.items("cells").single() as ObjectNode).put("retryEligible", "true")
            "attempt binding" -> outcome(next).put("cellId", "foreign")
        }
        fixture.archived()
        val failed = fixture.testing.retained(fixture.matrix)
        assertEquals("testing.matrix", failure(failed))
        assertTrue(wire.requestCount() <= 3)
    }

    @ParameterizedTest
    @ValueSource(strings = ["matrix", "page", "build", "catalogue"])
    fun propagatesTheOriginalSdkFailureAtTheRequestedRecoveryStage(stage: String) {
        val expected =
            when (stage) {
                "matrix" -> {
                    wire.fail("receipts.open", "TEST_MATRIX_UNAVAILABLE")
                    "TEST_MATRIX_UNAVAILABLE"
                }

                "page" -> {
                    wire.respond("receipts.open", fixture.matrixReply)
                    wire.fail("tests.matrices.open", "TEST_MATRIX_STALE")
                    "TEST_MATRIX_STALE"
                }

                "build" -> {
                    fixture.archived()
                    wire.fail("receipts.open", "TEST_BUILD_CHANGED")
                    "TEST_BUILD_CHANGED"
                }

                else -> {
                    fixture.archived()
                    repeat(2) { wire.respond("receipts.open", fixture.buildReply) }
                    wire.fail("tests.discover", "TEST_CATALOGUE_UNAVAILABLE")
                    "TEST_CATALOGUE_UNAVAILABLE"
                }
            }
        assertEquals(expected, failure(fixture.testing.retained(fixture.matrix)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["different build", "different operation", "different format", "changed catalogue"])
    fun refusesEvidenceThatDoesNotBelongToTheOriginalBuildAndCatalogue(field: String) {
        val receipt = outcome(fixture.first).items("receipts").single() as ObjectNode
        when (field) {
            "different build" -> receipt.putArray("dependencyReceiptIds").add("other-build")
            "different operation" -> receipt.put("operationId", "other-run")
            "different format" -> receipt.put("format", "jvm-class-archive")
            "changed catalogue" -> fixture.catalogue.put("revision", "other-revision")
        }
        fixture.archived()
        wire.respond("receipts.open", fixture.buildReply)
        fixture.currentBuild()
        assertEquals("testing.matrix", failure(fixture.testing.retained(fixture.matrix)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["changed", "still unavailable", "foreign cell"])
    fun checksWhyAnInterruptedCellIsNoLongerEligibleForRetry(dimension: String) {
        val cell = fixture.first.items("cells").single() as ObjectNode
        cell.put("retryEligible", false)
        val reviewed = sdkTestFixture("distance-retry-review.json")
        val response = reviewed.items("cells").single() as ObjectNode
        response.put("retryEligible", false)
        reviewed.remove("retryPlan")
        when (dimension) {
            "changed" -> {
                reviewed
                    .putArray("retryPrerequisites")
                    .addObject()
                    .put("code", "TEST_RETRY_BUILD_CHANGED")
                    .put("message", "The retained build changed.")
            }

            "foreign cell" -> {
                response.put("cellId", "other-cell")
            }
        }
        fixture.archived()
        wire.respond("tests.matrices.open", reviewed)
        val reopened = fixture.testing.retained(fixture.matrix)
        when (dimension) {
            "changed" -> assertEquals("TEST_RETRY_BUILD_CHANGED", failure(reopened))
            "foreign cell" -> assertEquals("testing.matrix", failure(reopened))
            else -> assertTrue(value(reopened).isEmpty())
        }
        assertEquals(4L, wire.requestCount())
        assertEquals(sdkIdeText(cell, "cellId"), sdkIdeText(wire.payload(3), "cellId"))
    }

    @Test
    fun preservesTheSdkDenialFromTheExactInterruptedCellReview() {
        val cell = fixture.first.items("cells").single() as ObjectNode
        cell.put("retryEligible", false)
        fixture.archived()
        wire.fail("tests.matrices.open", "TEST_RETRY_BUILD_CHANGED")

        val repeated = fixture.testing.retained(fixture.matrix)

        assertEquals("TEST_RETRY_BUILD_CHANGED", failure(repeated))
        assertEquals(sdkIdeText(cell, "cellId"), sdkIdeText(wire.payload(3), "cellId"))
        assertTrue(wire.payload(3).required("retryPlan").booleanValue())
        assertEquals(4L, wire.requestCount())
    }

    @Test
    fun retriesTheOriginalFailedDistanceCellWithAnSdkIssuedReviewInAFreshHost() {
        val before = fixture.reopenFailedCell()
        fixture.currentBuild()
        val review = sdkTestFixture("distance-retry-review.json")
        wire.respond("tests.matrices.open", review)
        fixture.operation(
            "tests.retry",
            sdkTestFixture("distance-retry-admission.json"),
            sdkTestEvents("retry"),
        )
        val running = fixture.testing.retry(fixture.retryRequest(before), before)
        val events = running.events().use { it.toList() }
        val terminal = events.last()
        val retry = checkNotNull(events.firstNotNullOfOrNull { it.snapshot }).cases.single()
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals("failed", retry.status)
        assertEquals(before.test, retry.test)
        assertEquals(before.build, retry.build)
        val original = checkNotNull(before.native)
        val retried = checkNotNull(retry.native)
        assertEquals(original.cellId, retried.cellId)
        assertEquals(original.matrixId, retried.retryOf)
        assertNotEquals(original.matrixId, retried.matrixId)
        assertNotEquals(before.evidence.single().receiptId, retry.evidence.single().receiptId)
        assertEquals(original.assertions.map { it.passed }, retried.assertions.map { it.passed })
        assertEquals(listOf(retry.evidence.single(), retried.matrixReceipt), terminal.outputs)
        val payload = wire.payload(9)
        assertEquals(original.matrixId, sdkIdeText(payload, "matrixId"))
        assertEquals(original.cellId, sdkIdeText(payload, "cellId"))
        assertEquals(fixture.matrix.identity, sdkIdeText(payload.required("matrixReceipt"), "digest"))
        assertEquals(
            sdkIdeText(review.required("retryPlan"), "planRevision"),
            sdkIdeText(payload.required("review"), "planRevision"),
        )
    }

    @ParameterizedTest
    @CsvSource(
        "another cell,Sarga retried another test cell.",
        "different prior matrix,Sarga reported a retry of another matrix.",
        "missing cells,Sarga returned an incomplete or repeated matrix cell selection.",
    )
    fun refusesARetryResultThatCannotBeAssignedToTheOriginalCell(
        scenario: String,
        message: String,
    ) {
        val before = fixture.reopenFailedCell()
        fixture.currentBuild()
        wire.respond("tests.matrices.open", sdkTestFixture("distance-retry-review.json"))
        val rows = sdkTestEvents("retry")
        val matrix = rows.last().required("result") as ObjectNode
        when (scenario) {
            "another cell" -> (matrix.items("cells").single() as ObjectNode).put("cellId", "unselected-cell")
            "different prior matrix" -> matrix.put("retryOf", "unselected-matrix")
            else -> matrix.putArray("cells")
        }
        fixture.operation("tests.retry", sdkTestFixture("distance-retry-admission.json"), rows)

        val events =
            fixture.testing
                .retry(fixture.retryRequest(before), before)
                .events()
                .use { it.toList() }
        val terminal = events.last()
        val result = checkNotNull(terminal.terminal) as Result.Failure
        assertEquals(message, result.diagnostics.single().message)
        assertTrue(events.all { it.outputs.isEmpty() })
        assertEquals(OperationPhase.FAILED, terminal.phase)
    }

    @ParameterizedTest
    @CsvSource(
        "matrix,matrixId",
        "matrix,selectionRevision",
        "receipt,receiptId",
        "receipt,digest",
        "build,receiptId",
        "build,digest",
        "selection,mode",
        "selection,toolchainId",
        "selection,toolchainRevision",
        "selection,choiceIds",
        "cell,cellId",
        "cell,retryEligible",
        "outcome,suiteId",
        "outcome,caseId",
        "outcome,roleId",
        "outcome,destinationId",
        "outcome,status",
    )
    fun refusesARefreshedRetryPlanForAnotherSavedSelection(
        section: String,
        field: String,
    ) {
        val before = fixture.reopenFailedCell()
        fixture.currentBuild()
        val review = sdkTestFixture("distance-retry-review.json")
        val selection = review.required("originalSelection") as ObjectNode
        val row =
            when (section) {
                "matrix" -> review
                "receipt" -> review.required("matrixReceipt") as ObjectNode
                "build" -> selection.required("build") as ObjectNode
                "selection" -> selection
                "cell" -> review.items("cells").single() as ObjectNode
                else -> outcome(review)
            }
        when (field) {
            "choiceIds" -> row.putArray("choiceIds").add("foreign")
            "retryEligible" -> row.put(field, false)
            "status" -> row.put(field, "passed")
            else -> row.put(field, "foreign")
        }
        wire.respond("tests.matrices.open", review)

        assertEquals("sdk.operation", failure(finishRetry(before)))
        assertEquals(9L, wire.requestCount())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "attempt operation", "attempt digest", "added receipt", "duplicate receipt",
            "previous evidence omitted", "previous evidence repeated",
        ],
    )
    fun refusesAChangedEvidenceSetForTheRetainedAttempt(dimension: String) {
        val before = fixture.reopenFailedCell()
        fixture.currentBuild()
        val review = sdkTestFixture("distance-retry-review.json")
        val receipts = outcome(review).withArray("receipts")
        when (dimension) {
            "attempt operation" -> {
                val attempt =
                    review
                        .items("cells")
                        .single()
                        .items("attempts")
                        .single() as ObjectNode
                attempt.put("operationId", "different-attempt")
            }

            "attempt digest" -> {
                (receipts.single() as ObjectNode).put("digest", "a".repeat(64))
            }

            "duplicate receipt" -> {
                receipts.add(receipts.single().deepCopy<ObjectNode>())
            }

            "added receipt", "previous evidence repeated" -> {
                receipts.add(receipts.single().deepCopy<ObjectNode>().put("receiptId", "another-attempt-receipt"))
            }
        }
        val selected =
            when (dimension) {
                "previous evidence omitted" -> before.copy(evidence = emptyList())
                "previous evidence repeated" -> before.copy(evidence = before.evidence + before.evidence)
                else -> before
            }
        wire.respond("tests.matrices.open", review)

        val rejected = finishRetry(selected) as Result.Failure

        assertEquals(
            "Sarga reviewed different evidence for the retained attempt.",
            rejected.diagnostics.single().message,
        )
        assertEquals(9L, wire.requestCount())
    }

    @Test
    fun stillUsesTheReviewedRetryWhenNeitherSavedAttemptReportsEvidence() {
        outcome(fixture.first).putArray("receipts")
        val before = fixture.reopenFailedCell()
        fixture.currentBuild()
        val review = sdkTestFixture("distance-retry-review.json")
        outcome(review).putArray("receipts")
        wire.respond("tests.matrices.open", review)
        wire.fail("tests.retry", "SDK_RETRY_NOT_AVAILABLE")

        val result = finishRetry(before)

        assertTrue(before.evidence.isEmpty())
        assertEquals("SDK_RETRY_NOT_AVAILABLE", failure(result))
        assertEquals(before.native?.cellId, sdkIdeText(wire.payload(9), "cellId"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["missing review", "prerequisite", "native denial", "legacy denial"])
    fun preservesTheOriginalNativeReasonWhenARetainedRetryCannotStart(stage: String) {
        val before = fixture.reopenFailedCell()
        fixture.currentBuild()
        val expected =
            when (stage) {
                "missing review" -> {
                    wire.fail("tests.matrices.open", "TEST_MATRIX_UNAVAILABLE")
                    "TEST_MATRIX_UNAVAILABLE"
                }

                "prerequisite" -> {
                    val review = sdkTestFixture("distance-retry-review.json")
                    review
                        .putArray("retryPrerequisites")
                        .addObject()
                        .put("code", "TEST_RETRY_BUILD_CHANGED")
                        .put("message", "The original compiled build is no longer available.")
                    wire.respond("tests.matrices.open", review)
                    "TEST_RETRY_BUILD_CHANGED"
                }

                "legacy denial" -> {
                    wire.fail("tests.retry", "TEST_RETRY_INELIGIBLE")
                    "TEST_RETRY_INELIGIBLE"
                }

                else -> {
                    wire.respond("tests.matrices.open", sdkTestFixture("distance-retry-review.json"))
                    wire.fail("tests.retry", "TEST_RETRY_INELIGIBLE")
                    "TEST_RETRY_INELIGIBLE"
                }
            }
        val selected =
            if (stage == "legacy denial") {
                before.copy(native = checkNotNull(before.native).copy(matrixReceipt = null))
            } else {
                before
            }
        assertEquals(expected, failure(finishRetry(before, selected)))
        if (stage == "legacy denial") {
            val payload = wire.payload(8)
            assertFalse(payload.has("matrixReceipt"))
            assertEquals(before.native?.matrixId, sdkIdeText(payload, "matrixId"))
            assertEquals(before.native?.selectionRevision, sdkIdeText(payload, "selectionRevision"))
        }
    }

    @ParameterizedTest
    @CsvSource(
        "passing cell,testing.retry",
        "missing native outcome,testing.retry",
        "changed build,TEST_RETRY_SELECTION_CHANGED",
        "changed catalogue,TEST_RETRY_SELECTION_CHANGED",
    )
    fun rejectsADifferentRetainedDistanceAttemptBeforeStartingTheSdkRetry(
        reason: String,
        expected: String,
    ) {
        val before = fixture.reopenFailedCell()
        fixture.currentBuild()
        val native = checkNotNull(before.native)
        val selected =
            when (reason) {
                "passing cell" -> {
                    before.copy(status = "passed")
                }

                "missing native outcome" -> {
                    before.copy(native = null)
                }

                "changed build" -> {
                    before.copy(
                        build = checkNotNull(before.build).copy(identity = "another-distance-build"),
                    )
                }

                else -> {
                    before.copy(native = native.copy(selectionRevision = "previous-distance-catalogue"))
                }
            }

        assertEquals(expected, failure(finishRetry(before, selected)))
        assertEquals(8L, wire.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["foreign case", "foreign suite", "foreign destination", "foreign role", "omitted choice"])
    fun refusesToReopenTheDistanceAttemptWithCoordinatesOutsideTheRetainedSelection(field: String) {
        val saved = outcome(fixture.first)
        val selection = fixture.first.required("originalSelection") as ObjectNode
        when (field) {
            "foreign case" -> saved.put("caseId", "another-distance-case")
            "foreign suite" -> saved.put("suiteId", "other-distance-suite")
            "foreign destination" -> saved.put("destinationId", "desktop-editor-play")
            "foreign role" -> saved.put("roleId", "server")
            else -> selection.putArray("choiceIds")
        }
        fixture.next.set<JsonNode>("originalSelection", selection.deepCopy())
        fixture.archived()
        wire.respond("receipts.open", fixture.buildReply)
        fixture.currentBuild()

        val result = fixture.testing.retained(fixture.matrix)

        assertEquals("testing.matrix", failure(result))
        assertEquals(6L, wire.requestCount())
    }

    private fun finishRetry(
        before: TestCaseResult,
        selected: TestCaseResult = before,
    ): Result<TestRunResult> =
        fixture.testing
            .retry(
                fixture.retryRequest(before),
                selected,
            ).events()
            .use { checkNotNull(it.toList().last().terminal) }

    private fun outcome(page: JsonNode): ObjectNode =
        page
            .items("cells")
            .single()
            .items("attempts")
            .last()
            .required("outcome") as ObjectNode
}

private fun <T> value(result: Result<T>): T = (result as Result.Success).value

private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
