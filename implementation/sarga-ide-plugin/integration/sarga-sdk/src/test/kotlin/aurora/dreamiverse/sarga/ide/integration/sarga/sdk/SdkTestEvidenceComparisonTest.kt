package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkTestEvidenceComparisonTest {
    @TempDir
    lateinit var root: Path

    private lateinit var fixture: SdkDistanceTestEvidence
    private lateinit var comparison: SdkTestEvidence
    private val wire get() = fixture.replay

    @BeforeEach
    fun selectTheInstalledSdkReceiptPair() {
        fixture = SdkDistanceTestEvidence(root)
        comparison = SdkTestEvidence(wire.channel)
    }

    @AfterEach
    fun closeWorkspaceBinding() = fixture.close()

    @ParameterizedTest
    @ValueSource(strings = ["retry", "different"])
    fun preservesMeasuredValuesAndTheSdkReasonForOmittingADelta(pair: String) {
        val reply = sdkTestFixture("distance-$pair-comparison.json")
        val request = request(reply)
        wire.respond("evidence.compare", reply)
        val result = (comparison.compare(request) as Result.Success).value
        assertEquals(request.before, result.before)
        assertEquals(request.after, result.after)
        val observed = result.differences.getValue("test-cell-elapsed")
        val metric = reply.items("metrics").single()
        assertEquals("${sdkIdeText(metric, "baseline")} ms → ${sdkIdeText(metric, "candidate")} ms", observed)
        assertFalse(observed.contains("Δ"))
        assertTrue(
            result.diagnostics
                .single()
                .message
                .contains("hardware"),
        )
        assertEquals(
            pair == "different",
            result.diagnostics
                .single()
                .message
                .contains("settings"),
        )
        assertTrue(result.differences.getValue("measurement.settings").contains("incorrect-distance"))
        assertEquals(listOf(request.before.receiptId, request.after.receiptId), wire.payload(0).strings("receiptIds"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "different pair",
            "different receipt ID",
            "different digest",
            "different URI",
            "different format",
            "repeated metric",
            "foreign baseline",
            "foreign candidate",
        ],
    )
    fun refusesMetricsFromAReceiptRevisionOtherThanTheSelectedPair(dimension: String) {
        val reply = sdkTestFixture("distance-retry-comparison.json")
        val request = request(reply)
        val wrapper = reply.items("receipts").first()
        val record = wrapper.required("receipt") as ObjectNode
        val metric = reply.items("metrics").single() as ObjectNode
        when (dimension) {
            "different pair" -> reply.putArray("receipts").add(wrapper)
            "different receipt ID" -> record.put("receiptId", "unrelated-result")
            "different format" -> record.put("format", "jvm-class-archive")
            "different digest" -> record.put("digest", "f".repeat(64))
            "different URI" -> record.put("uri", "file:///recorded/another-test")
            "repeated metric" -> reply.withArray("metrics").add(metric.deepCopy())
            "foreign baseline" -> metric.put("baselineId", "foreign")
            else -> metric.put("candidateId", "foreign")
        }
        wire.respond("evidence.compare", reply)
        assertEquals("sdk.evidence", (comparison.compare(request) as Result.Failure).diagnostics.single().code)
    }

    @ParameterizedTest
    @ValueSource(strings = ["measured delta", "unit omitted", "baseline omitted", "candidate omitted"])
    fun rendersOnlyTheMetricValuesActuallyPresentInTheSdkReply(dimension: String) {
        val reply = sdkTestFixture("distance-retry-comparison.json")
        val request = request(reply)
        val metric = reply.items("metrics").single() as ObjectNode
        val before = sdkIdeText(metric, "baseline")
        val after = sdkIdeText(metric, "candidate")
        metric.putArray("incompatibilities")
        val expected =
            when (dimension) {
                "measured delta" -> {
                    metric.put("delta", "3.5")
                    "$before ms → $after ms (Δ 3.5 ms)"
                }

                "unit omitted" -> {
                    metric.remove("unit")
                    "$before → $after"
                }

                "baseline omitted" -> {
                    metric.remove("baseline")
                    "unreported ms → $after ms"
                }

                else -> {
                    metric.putNull("candidate")
                    "$before ms → unreported ms"
                }
            }
        wire.respond("evidence.compare", reply)

        val view = (comparison.compare(request) as Result.Success).value

        assertEquals(expected, view.differences.getValue("test-cell-elapsed"))
        assertTrue(view.diagnostics.isEmpty())
        assertEquals(request.before, view.before)
        assertEquals(request.after, view.after)
    }

    @Test
    fun keepsTheOriginalReceiptMetadataWhenTheProviderPublishesNoMetric() {
        val reply = sdkTestFixture("distance-retry-comparison.json")
        val request = request(reply)
        reply.putArray("metrics")
        wire.respond("evidence.compare", reply)
        val result = (comparison.compare(request) as Result.Success).value
        assertEquals("testing.no-published-metrics", result.diagnostics.single().code)
        assertTrue(result.differences.values.any { it.contains("local-desktop") })
        assertFalse("test-cell-elapsed" in result.differences)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "same receipt", "missing receipt", "missing target", "another target", "another SDK",
            "another project", "another module",
        ],
    )
    fun doesNotCompareEvidenceOutsideTheSelectedInventory(dimension: String) {
        val request = request(sdkTestFixture("distance-retry-comparison.json"))
        val after =
            when (dimension) {
                "same receipt" -> {
                    request.before
                }

                "missing receipt" -> {
                    request.after.copy(receiptId = null)
                }

                "missing target" -> {
                    request.after.copy(target = null)
                }

                "another project" -> {
                    request.after.copy(
                        target =
                            wire.target.copy(
                                workspace = wire.target.workspace.copy(root = root.resolve("another-project").toUri()),
                            ),
                    )
                }

                "another module" -> {
                    request.after.copy(target = wire.target.copy(module = ":other"))
                }

                "another target" -> {
                    request.after.copy(target = wire.target.copy(target = "another"))
                }

                else -> {
                    request.after.copy(target = wire.target.copy(sdk = "another-sdk"))
                }
            }
        val result = comparison.compare(request.copy(after = after)) as Result.Failure
        assertEquals("sdk.unsupported", result.diagnostics.single().code)
        assertEquals(0L, wire.requestCount())
    }

    @Test
    fun preservesTheUnderlyingSdkComparisonFailure() {
        val request = request(sdkTestFixture("distance-retry-comparison.json"))
        wire.fail("evidence.compare", "RECEIPT_NOT_FOUND")
        assertEquals("RECEIPT_NOT_FOUND", (comparison.compare(request) as Result.Failure).diagnostics.single().code)
    }

    private fun request(reply: ObjectNode): ResultComparison {
        val selected = reply.items("receipts").map { fixture.replyRef(it.required("receipt")) }
        return ResultComparison(selected.first(), selected.last(), "test")
    }
}
