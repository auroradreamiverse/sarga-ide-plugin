package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkRuntimeInsightsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var retained: ObjectNode
    private lateinit var review: ObjectNode
    private lateinit var ref: ArtefactRef
    private lateinit var handoff: SdkRuntimeInsights

    @BeforeEach
    fun loadTheSavedCourseTraceReceiptAndItsReadOnlyReview() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-sdk-host")
        Files.writeString(
            replay.scope.root.resolve("sarga.project.json"),
            """{"targets":[{"id":":course"}]}""",
        )
        retained = capture("course-insights-receipt.json")
        review = capture("course-insights-review.json")
        val receipt = retained.required("receipt")
        ref =
            ArtefactRef(
                URI(sdkIdeText(receipt, "uri")),
                sdkIdeText(receipt, "format"),
                sdkIdeText(receipt, "digest"),
                replay.target,
                null,
                null,
                sdkIdeText(receipt, "receiptId"),
            )
        handoff = SdkRuntimeInsights(replay.channel, ref)
    }

    @AfterEach
    fun stopTheReplayedHost() = replay.close()

    @Test
    fun preservesTheReadOnlyReopenFailureWithoutInspectingAnotherTrace() {
        replay.fail("receipts.open", "RECEIPT_NOT_FOUND")
        assertEquals("RECEIPT_NOT_FOUND", failure(handoff.open()))
        assertEquals(1L, replay.requestCount())
        assertEquals(ref.receiptId, sdkIdeText(replay.payload(0), "receiptId"))
        assertEquals(ref.identity, sdkIdeText(replay.payload(0), "expectedDigest"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["availability", "receiptId", "digest", "format", "formatVersion", "uri", "targetId", "kind"],
    )
    fun refusesAnotherCaptureBeforeRequestingNativeHandoff(dimension: String) {
        val record = retained.required("receipt") as ObjectNode
        when (dimension) {
            "availability" -> retained.put("availability", "missing")
            "kind" -> (record.required("runtimeCapture") as ObjectNode).put("kind", "trace")
            "formatVersion" -> record.put("formatVersion", 2)
            "uri" -> record.put("uri", "file:///recorded/another.utrace")
            else -> record.put(dimension, "foreign")
        }
        replay.respond("receipts.open", retained)
        assertThrows(IllegalArgumentException::class.java) { handoff.open() }
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun declinesTraceHandoffsWithoutApprovalForTheActiveWorkspace() {
        val workspace = replay.target.workspace
        val grant = ActionGrant(workspace, "inspection.open-native", true, ref.identity, "Open the saved Course trace")
        val other = workspace.copy(revision = workspace.revision + 1)
        val foreign = ref.copy(target = replay.target.copy(workspace = other))
        val inspection = SdkNativeInspection(replay.channel)
        val invalid =
            listOf(
                ref.copy(target = null) to grant,
                ref to grant.copy(selectionFingerprint = "0".repeat(64)),
                foreign to grant.copy(workspace = other),
            )

        for ((target, approval) in invalid) {
            assertEquals("sdk.unapproved", failure(inspection.openSavedInsights(target, approval)))
        }
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["removed receipt", "unrecorded capture", "changed capture"])
    fun reportsTheExactFailureForAnApprovedButUnavailableInsightsTrace(state: String) {
        val workspace = replay.target.workspace
        val grant = ActionGrant(workspace, "inspection.open-native", true, ref.identity, "Open the saved Course trace")
        val inspection = SdkNativeInspection(replay.channel)
        val offered =
            when (state) {
                "removed receipt" -> {
                    replay.fail("receipts.open", "RECEIPT_NOT_FOUND")
                    ref
                }

                "unrecorded capture" -> ref.copy(receiptId = null)
                else -> {
                    retained.put("availability", "stale")
                    replay.respond("receipts.open", retained)
                    ref
                }
            }

        val rejected = inspection.openSavedInsights(offered, grant) as Result.Failure
        val diagnostic = rejected.diagnostics.single()
        val expected = if (state == "removed receipt") "RECEIPT_NOT_FOUND" else "sdk.runtime-insights"
        assertEquals(expected, diagnostic.code)
        if (state == "unrecorded capture") {
            assertEquals("Select a saved SDK capture receipt.", diagnostic.message)
            assertEquals(0L, replay.requestCount())
        } else {
            assertEquals(1L, replay.requestCount())
            if (state == "changed capture") assertEquals("The saved Insights capture changed.", diagnostic.message)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun explainsWhyAReceiptWithoutAnOriginalObservationCannotBeOpened(explicitNull: Boolean) {
        val receipt = retained.required("receipt") as ObjectNode
        if (explicitNull) receipt.putNull("runtimeCapture") else receipt.remove("runtimeCapture")
        replay.respond("receipts.open", retained)
        assertEquals("sdk.runtime-insights-evidence", failure(handoff.open()))
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["availability", "observation"])
    fun refusesAReviewForAnotherSavedRuntimeCheckpoint(field: String) {
        review.put(field, "different")
        replay.respond("receipts.open", retained)
        replay.respond("runtime.inspect", review)
        assertThrows(IllegalArgumentException::class.java) { handoff.open() }
        assertEquals(2L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["lookup failure", "missing option", "missing prerequisites"])
    fun surfacesTheOriginalSdkReasonWhenTheTraceCannotBeOpened(case: String) {
        replay.respond("receipts.open", retained)
        val expected =
            when (case) {
                "lookup failure" -> {
                    replay.fail("runtime.inspect", "RUNTIME_OBSERVATION_NOT_FOUND")
                    "RUNTIME_OBSERVATION_NOT_FOUND"
                }

                "missing option" -> {
                    review.remove("captureOptions")
                    replay.respond("runtime.inspect", review)
                    "sdk.runtime-insights"
                }

                else -> {
                    val option = review.items("captureOptions").single() as ObjectNode
                    option.put("state", "missingPrerequisites").remove("reviewRevision")
                    option
                        .putArray("prerequisites")
                        .addObject()
                        .put("code", "UNREAL_INSIGHTS_UNAVAILABLE")
                        .put("message", "The installed Unreal tool lacks the Insights reader.")
                    replay.respond("runtime.inspect", review)
                    "UNREAL_INSIGHTS_UNAVAILABLE"
                }
            }
        assertEquals(expected, failure(handoff.open()))
        assertEquals(2L, replay.requestCount())
    }

    @Test
    fun forwardsTheReviewedCourseCheckpointAndRetainsNativeAdmissionFailure() {
        replay.respond("receipts.open", retained)
        replay.respond("runtime.inspect", review)
        replay.fail("runtime.capture", "RUNTIME_CAPTURE_PREREQUISITE")
        assertEquals("RUNTIME_CAPTURE_PREREQUISITE", failure(handoff.open()))
        val observation = retained.required("receipt").required("runtimeCapture").required("observation")
        val inspection = replay.payload(1)
        assertEquals(observation.required("binding"), inspection.required("binding"))
        assertEquals(listOf("process"), inspection.strings("topics"))
        assertEquals(ref.receiptId, sdkIdeText(inspection, "recordedReceiptId"))
        val selected = replay.payload(2)
        assertEquals(observation, selected.required("observation"))
        assertEquals(observation.required("sequence"), selected.required("observationSequence"))
        assertEquals(ref.identity, sdkIdeText(selected.required("sourceReceipt"), "digest"))
        assertEquals(
            sdkIdeText(review.items("captureOptions").single(), "reviewRevision"),
            sdkIdeText(selected.required("review"), "planRevision"),
        )
        assertEquals("unreal-insights.open", sdkIdeText(selected, "kind"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "wrong tool", "wrong operation", "wrong receipt", "remote", "foreign", "gone",
            "changed",
        ],
    )
    fun refusesAnInvalidNativeSnapshotOfTheReviewedTrace(dimension: String) {
        val reply = completed()
        val native = reply.required("result") as ObjectNode
        val directory =
            Files.createDirectories(
                replay.scope.root.resolve(".sarga-local/runtime-captures/insights-review"),
            )
        val snapshot = directory.resolve("observation.utrace")
        when (dimension) {
            "wrong tool" -> {
                native.put("toolProfileId", "foreign")
            }

            "wrong operation" -> {
                native.put("operationId", "foreign")
            }

            "wrong receipt" -> {
                (native.required("receipt") as ObjectNode).put("receiptId", "foreign")
            }

            "remote" -> {
                native.put("nativeUri", "https://example.invalid/course.utrace")
            }

            "foreign" -> {
                native.put(
                    "nativeUri",
                    replay.scope.root.parent
                        .resolve("foreign.utrace")
                        .toUri()
                        .toASCIIString(),
                )
            }

            else -> {
                if (dimension == "changed") Files.writeString(snapshot, "unrelated SDK trace bytes")
                native.put("nativeUri", snapshot.toUri().toASCIIString())
            }
        }
        observe(reply, 0)
        val error = assertThrows(IllegalArgumentException::class.java) { handoff.open() }
        val expected =
            when (dimension) {
                "remote" -> {
                    "Sarga did not return a local Insights snapshot."
                }

                "foreign", "gone" -> {
                    "Sarga returned an invalid Insights snapshot path."
                }

                "changed" -> {
                    "The native Insights snapshot differs from the reviewed trace."
                }

                else -> {
                    "Sarga opened a different trace or tool."
                }
            }
        assertEquals(expected, error.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["original locator", "workspace file", "unowned capture file"])
    fun requiresANewSnapshotInsideTheSdkCaptureDirectory(location: String) {
        val reply = completed()
        val native = reply.required("result") as ObjectNode
        val path =
            when (location) {
                "original locator" -> {
                    ref.uri
                }

                "workspace file" -> {
                    Files
                        .writeString(
                            replay.scope.root.resolve("unrelated.utrace"),
                            "unrelated SDK trace",
                        ).toUri()
                }

                else -> {
                    val parent = Files.createDirectories(replay.scope.root.resolve(".sarga-local/runtime-captures"))
                    val trace = parent.resolve("unowned.utrace")
                    checkNotNull(javaClass.getResourceAsStream("/sdk-pipeline-replies/course-trace.json"))
                        .use { Files.copy(it, trace) }
                    trace.toUri()
                }
            }
        native.put("nativeUri", path.toASCIIString())
        observe(reply, 0)
        val error = assertThrows(IllegalArgumentException::class.java) { handoff.open() }
        assertEquals("Sarga returned an invalid Insights snapshot path.", error.message)
    }

    @Test
    fun requiresACanonicalSnapshotPathUnderTheReviewedInsightsCapture() {
        val reply = completed()
        val native = reply.required("result") as ObjectNode
        val directory =
            Files.createDirectories(
                replay.scope.root.resolve(".sarga-local/runtime-captures/insights-review"),
            )
        val snapshot = directory.resolve("course.utrace")
        checkNotNull(javaClass.getResourceAsStream("/sdk-pipeline-replies/course-trace.json"))
            .use { Files.copy(it, snapshot) }
        val alias = Files.createSymbolicLink(directory.resolveSibling("insights-alias"), directory)
        native.put("nativeUri", alias.resolve(snapshot.fileName).toUri().toASCIIString())
        observe(reply, 0)

        val rejected = assertThrows(IllegalArgumentException::class.java) { handoff.open() }

        assertEquals("Sarga returned an invalid Insights snapshot path.", rejected.message)
    }

    @Test
    fun retainsANativeOpenFailureAfterAdmission() {
        val reply = completed().put("status", "failed")
        reply
            .putArray("diagnostics")
            .addObject()
            .put("code", "UNREAL_INSIGHTS_OPEN_FAILED")
            .put("message", "The native reader could not open the saved trace.")
        observe(reply, 1)
        assertEquals("UNREAL_INSIGHTS_OPEN_FAILED", failure(handoff.open()))
    }

    @Test
    fun keepsTheNativeRuntimeChoiceUnavailableWithoutInventingACaptureReview() {
        replay.respond("receipts.open", retained)
        val choice = review.items("captureOptions").single() as ObjectNode
        choice.put("state", "unsupported").remove("reviewRevision")
        choice.putArray("prerequisites")
        replay.respond("runtime.inspect", review)

        val rejected = handoff.open() as Result.Failure

        assertEquals("sdk.runtime-insights", rejected.diagnostics.single().code)
        assertEquals(2L, replay.requestCount())
    }

    private fun observe(
        terminal: ObjectNode,
        exit: Int,
    ) {
        replay.respond("receipts.open", retained)
        replay.respond("runtime.inspect", review)
        val id = sdkIdeText(terminal, "operationId")
        val accepted = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", id)
        accepted
            .putObject("result")
            .put("operationId", id)
            .put("hostGeneration", "recorded-sdk-host")
            .put("admittedRevision", "recorded-checkpoint")
        replay.records("runtime.capture", listOf(accepted), 0)
        replay.records("operation.observe", listOf(terminal), exit)
    }

    private fun completed(): ObjectNode {
        val id = "course-insights-handoff"
        val terminal =
            sdkIdeJson
                .createObjectNode()
                .put("type", "terminal")
                .put("status", "ok")
                .put("operationId", id)
        terminal.putArray("receiptIds")
        terminal
            .putObject("result")
            .put("operationId", id)
            .put("toolProfileId", "unreal-insights.open")
            .set<JsonNode>("receipt", retained.required("receipt").deepCopy<ObjectNode>())
        return terminal
    }

    private fun failure(result: Result<URI>): String = (result as Result.Failure).diagnostics.single().code

    private fun capture(name: String): ObjectNode =
        checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/$name"))
            .use { sdkIdeJson.readTree(it) as ObjectNode }
}
