package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkLiveTestMatrixTest {
    @TempDir
    lateinit var root: Path

    private lateinit var fixture: SdkDistanceTestEvidence
    private val wire get() = fixture.replay

    @BeforeEach
    fun selectTheInstalledSdkDistanceCases() {
        fixture = SdkDistanceTestEvidence(root)
    }

    @AfterEach
    fun closeWorkspaceBinding() = fixture.close()

    @Test
    fun retainsRealPassingAndFailingAssertionsAndTheirExactEvidenceOnMatrixFailure() {
        val records = sdkTestEvents("matrix")
        val resulting = run(records)
        val snapshot = checkNotNull(resulting.firstNotNullOfOrNull { it.snapshot })
        val cases = snapshot.cases.associateBy { it.test.id }
        val passed = checkNotNull(cases["correct-distance"])
        val failed = checkNotNull(cases["incorrect-distance"])
        val terminal = resulting.last()
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals("passed", passed.status)
        assertEquals("failed", failed.status)
        assertEquals("length", checkNotNull(passed.native).assertions.single().id)
        assertTrue(checkNotNull(passed.native).assertions.single().passed)
        val assertion = checkNotNull(failed.native).assertions.single()
        assertFalse(assertion.passed)
        assertEquals("actual 2.5 m, expected 25.0 m", assertion.message)
        assertEquals(fixture.build, failed.build)
        assertEquals(2, checkNotNull(failed.native).logs.size)
        assertTrue(
            resulting.any {
                it.stage == checkNotNull(passed.native).cellId &&
                    it.phase == OperationPhase.COMPLETED
            },
        )
        assertTrue(
            resulting.any { it.stage == checkNotNull(failed.native).cellId && it.phase == OperationPhase.FAILED },
        )
        assertEquals(3, terminal.outputs.size)
        assertTrue(terminal.outputs.containsAll(passed.evidence + failed.evidence))
        val payload = wire.payload(2)
        assertEquals(fixture.build.receiptId, sdkIdeText(payload, "buildReceiptId"))
        assertEquals(fixture.build.identity, sdkIdeText(payload, "buildDigest"))
        assertEquals(fixture.request.choiceIds, payload.strings("choiceIds"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "matrix id",
            "build id",
            "build digest",
            "revision",
            "unexpected retry",
            "role",
            "case",
            "destination",
            "foreign receipt",
            "wrong format",
            "wrong dependency",
            "duplicate",
            "missing cell",
            "invalid assertion",
            "invalid duration",
            "unknown phase",
        ],
    )
    fun rejectsMatrixResultsThatDoNotDescribeTheApprovedExecution(dimension: String) {
        val native = sdkTestEvents("matrix")
        val matrix = native.last().required("result") as ObjectNode
        val row = matrix.items("cells").first() as ObjectNode
        val receipt = row.items("receipts").single() as ObjectNode
        changeMatrixRecord(dimension, matrix, row, receipt)
        val result = run(native).last()
        assertEquals(OperationPhase.FAILED, result.phase)
        assertEquals("sdk.operation", failure(checkNotNull(result.terminal)))
        assertTrue(result.outputs.isEmpty())
    }

    private fun changeMatrixRecord(
        dimension: String,
        matrix: ObjectNode,
        row: ObjectNode,
        receipt: ObjectNode,
    ) {
        val matrixField =
            mapOf(
                "matrix id" to "matrixId",
                "build id" to "buildReceiptId",
                "build digest" to "buildDigest",
                "revision" to "selectionRevision",
                "unexpected retry" to "retryOf",
            )[dimension]
        if (matrixField != null) {
            matrix.put(matrixField, "unrelated")
            return
        }
        when (dimension) {
            "role" -> {
                row.put("roleId", "another-role")
            }

            "case" -> {
                row.put("caseId", "foreign-case")
            }

            "destination" -> {
                row.put("destinationId", "other-destination")
            }

            "foreign receipt" -> {
                receipt.put("operationId", "other-run")
            }

            "wrong format" -> {
                receipt.put("format", "jvm-class-archive")
            }

            "wrong dependency" -> {
                receipt.putArray("dependencyReceiptIds").add("other-build")
            }

            "duplicate" -> {
                matrix.putArray("cells").add(row).add(row.deepCopy())
            }

            "missing cell" -> {
                matrix.putArray("cells").add(row)
            }

            "invalid assertion" -> {
                (row.items("assertions").single() as ObjectNode).put("passed", "true")
            }

            "invalid duration" -> {
                row.put("elapsedMillis", -1)
            }

            else -> {
                row.put("status", "scheduled")
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["null", "absent", "cancelled", "unknown failure"])
    fun handlesMissingNativeMatrixEvidenceWithoutInventingCases(state: String) {
        val records = sdkTestEvents("matrix")
        val completion = records.last()
        completion.putArray("diagnostics")
        val expected =
            when (state) {
                "null" -> {
                    completion.putNull("result").put("status", "ok")
                    "testing.matrix-evidence"
                }

                "absent" -> {
                    completion.remove("result")
                    completion.put("status", "ok")
                    "testing.matrix-evidence"
                }

                "cancelled" -> {
                    completion.putNull("result").put("status", "cancelled")
                    "sdk.cancelled"
                }

                else -> {
                    completion.remove("result")
                    "testing.native-failed"
                }
            }
        val ended = run(records).last()
        assertEquals(expected, failure(checkNotNull(ended.terminal)))
        assertTrue(ended.outputs.isEmpty())
        assertEquals(
            if (state == "cancelled") OperationPhase.CANCELLED else OperationPhase.FAILED,
            ended.phase,
        )
    }

    @ParameterizedTest
    @CsvSource(
        "no case,testing.selection,0",
        "no build,testing.review,0",
        "unretained build,testing.review,0",
        "grant,testing.review,0",
        "undeclared project,sdk.unsupported,0",
        "duplicate choice,testing.selection,2",
        "duplicate role,testing.selection,2",
        "no destination,testing.selection,2",
        "native discovery unavailable,OPERATION_UNAVAILABLE,2",
    )
    fun declinesIncompleteOrUnapprovedSelectionsBeforeNativeAdmission(
        dimension: String,
        expected: String,
        nativeReads: Long,
    ) {
        val saved = fixture.request
        val request =
            when (dimension) {
                "no case" -> {
                    saved.copy(cases = emptyList())
                }

                "no build" -> {
                    saved.copy(build = null)
                }

                "unretained build" -> {
                    saved.copy(build = checkNotNull(saved.build).copy(receiptId = null))
                }

                "undeclared project" -> {
                    Files.delete(wire.scope.root.resolve("sarga.project.json"))
                    saved
                }

                "native discovery unavailable" -> {
                    wire.respond("receipts.open", fixture.buildReply)
                    wire.fail("tests.discover", "OPERATION_UNAVAILABLE")
                    saved
                }

                "grant" -> {
                    saved.copy(grant = saved.grant.copy(trusted = false))
                }

                "duplicate choice" -> {
                    saved.copy(choiceIds = saved.choiceIds + saved.choiceIds.first())
                }

                "duplicate role" -> {
                    saved.copy(roleIds = listOf("main", "main"))
                }

                else -> {
                    saved.copy(destinations = emptyList())
                }
            }
        if (dimension in setOf("duplicate choice", "duplicate role", "no destination")) fixture.currentBuild()
        val terminal =
            fixture.testing
                .run(request)
                .events()
                .use { it.toList().last() }
        assertEquals(expected, failure(checkNotNull(terminal.terminal)))
        assertEquals(nativeReads, wire.requestCount())
    }

    @Test
    fun preservesTheNativeUnrealAutomationDurationAndReceiptBoundLogs() {
        val matrix = sdkTestFixture("course-audio-matrix-first.json")
        val row =
            matrix
                .items("cells")
                .single()
                .items("attempts")
                .single()
                .required("outcome")
                .deepCopy<ObjectNode>()
        val record = row.items("receipts").single()
        val course = fixture.replay.target.copy(target = "course")
        val receipt =
            SdkReceiptRecord(record, SdkBuildScope(fixture.replay.scope.root, course), "current")
                .summary(course, emptyList())
                .ref
        val original = row.strings("logs").map(::URI)
        assertEquals(2, original.size)
        row
            .withArray(
                "logs",
            ).add("https://example.invalid/automation.log")
            .add("file:///recorded/unrelated/automation.log")
        row.withArray("logs").add("${receipt.uri.toASCIIString()}sub/../stdout.utf8")
        assertEquals(original, sdkTestLogs(row, listOf(receipt)))
        assertEquals(row.required("elapsedMillis").longValue(), sdkTestDuration(row)?.toMillis())
        assertTrue(sdkTestAssertions(row).isEmpty())
    }

    @Test
    fun retainsCellEvidenceWhenAnOlderResponseOmitsTheArchive() {
        val rows = sdkTestEvents("matrix")
        val completion = rows.last()
        val matrix = completion.required("result") as ObjectNode
        matrix.putNull("matrixReceipt")
        val result = run(rows).firstNotNullOfOrNull { it.snapshot }
        val failed = checkNotNull(result).cases.single { it.test.id == "incorrect-distance" }
        assertNotNull(failed.evidence.single().receiptId)
        assertEquals(null, failed.native?.matrixReceipt)
    }

    @ParameterizedTest
    @ValueSource(strings = ["1.5", "\"900\"", "18446744073709551616", "null"])
    fun refusesDurationsThatCannotDescribeAnExactNativeTestInterval(elapsed: String) {
        val records = sdkTestEvents("matrix")
        val row =
            records
                .last()
                .required("result")
                .items("cells")
                .first() as ObjectNode
        row.set<JsonNode>("elapsedMillis", sdkIdeJson.readTree(elapsed))

        val finished = run(records).last()

        val failure = checkNotNull(finished.terminal) as Result.Failure
        assertEquals("Sarga returned an invalid test duration.", failure.diagnostics.single().message)
        assertTrue(finished.outputs.isEmpty())
    }

    @Test
    fun preservesAnSdkSkippedTestWithoutInventingAnAssertionOrTime() {
        val records = sdkTestEvents("matrix")
        val matrix = records.last().required("result")
        val cell = matrix.items("cells").first() as ObjectNode
        val id = sdkIdeText(cell, "cellId")
        cell.put("status", "skipped")
        cell.putArray("assertions")
        cell.remove("elapsedMillis")
        val relatedUpdates = records.dropLast(1).filter { it.path("stageId").textValue() == id }
        check(relatedUpdates.isNotEmpty())
        relatedUpdates.last().put("state", "skipped")

        val events = run(records)
        val evidence = checkNotNull(events.firstNotNullOfOrNull { it.snapshot })
        val skipped = evidence.cases.single { it.native?.cellId == id }

        assertEquals("skipped", skipped.status)
        assertNull(skipped.duration)
        assertTrue(checkNotNull(skipped.native).assertions.isEmpty())
        assertTrue(events.any { it.stage == id && it.phase == OperationPhase.SKIPPED })
    }

    @Test
    fun refusesASameNamedTestFromAnotherSuiteInTheNativeResult() {
        val records = sdkTestEvents("matrix")
        val row =
            records
                .last()
                .required("result")
                .items("cells")
                .first() as ObjectNode
        row.put("suiteId", "unrelated-distance-suite")

        val finished = run(records).last()

        assertEquals("sdk.operation", failure(checkNotNull(finished.terminal)))
        assertTrue(finished.outputs.isEmpty())
    }

    @Test
    fun preservesCompletedDistanceEvidenceWhenTheSdkCancelsTheRemainingCell() {
        val records = sdkTestEvents("matrix")
        val completion = records.last().put("status", "cancelled")
        completion.putArray("diagnostics")
        val matrix = completion.required("result")
        val failed = matrix.items("cells").single { sdkIdeText(it, "caseId") == "incorrect-distance" } as ObjectNode
        val cellId = sdkIdeText(failed, "cellId")
        failed.put("status", "cancelled")
        failed.putArray("assertions")
        val updates = records.dropLast(1).filter { it.path("stageId").textValue() == cellId }
        updates.last().put("state", "cancelled")

        val events = run(records)
        val snapshot = checkNotNull(events.firstNotNullOfOrNull { it.snapshot })
        val cases = snapshot.cases.associateBy { it.test.id }
        val terminal = events.last()

        assertEquals(OperationPhase.CANCELLED, terminal.phase)
        assertEquals("sdk.cancelled", failure(checkNotNull(terminal.terminal)))
        assertEquals("passed", cases.getValue("correct-distance").status)
        assertEquals("cancelled", cases.getValue("incorrect-distance").status)
        assertTrue(checkNotNull(cases.getValue("incorrect-distance").native).assertions.isEmpty())
        assertTrue(terminal.outputs.containsAll(cases.getValue("correct-distance").evidence))
        assertTrue(events.any { it.stage == cellId && it.phase == OperationPhase.CANCELLED })
    }

    private fun run(
        rows: List<ObjectNode>,
        request: TestRunRequest = fixture.request,
    ): List<OperationEvent<TestRunResult>> {
        fixture.currentBuild()
        fixture.operation("tests.start", sdkTestFixture("distance-matrix-admission.json"), rows)
        return fixture.testing
            .run(request)
            .events()
            .use { it.toList() }
    }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
}
