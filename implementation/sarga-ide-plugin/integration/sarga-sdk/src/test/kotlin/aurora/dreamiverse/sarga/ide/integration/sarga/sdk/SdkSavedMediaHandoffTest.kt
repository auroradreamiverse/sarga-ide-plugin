package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.nio.file.Files
import java.nio.file.Path

/** Uses the real Course PNG and SDK-approved tool plan while testing malformed handoff terminal records. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkSavedMediaHandoffTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var handoff: SdkMediaHandoff
    private lateinit var captured: JsonNode
    private lateinit var frame: Path

    @BeforeEach
    fun loadTheSavedCourseFrameAndItsToolPlan() {
        replay = SdkRequestReplay(root, "course")
        captured =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-saved-media-handoff.json"))
                .use { sdkIdeJson.readTree(it) }
        frame = copyNativePreview("course-frame.png", replay.scope.root)
        val receipt =
            nativePreviewReply(
                "course-frame-receipt.json",
            ).required("receipt") as ObjectNode
        receipt.put("uri", frame.toUri().toASCIIString())
        val ref = SdkReceiptRecord(receipt, replay.scope, "current").summary(replay.target, emptyList()).ref
        handoff = SdkMediaHandoff(replay.scope, replay.requests, MediaHandoffSelection(ref, null))
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun returnsTheOriginalSdkToolDiagnosticForAnUnavailableReview() {
        val unavailable = captured.required("unavailable")
        replay.respond("media.handoff.plan", unavailable)
        val plan = (handoff.plan() as Result.Success).value
        val rejected = handoff.open(plan) as Result.Failure
        assertEquals(plan.prerequisites, rejected.diagnostics)
        assertEquals(
            sdkIdeText(unavailable.items("prerequisites").single(), "code"),
            rejected.diagnostics.single().code,
        )
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun requiresANativeReviewBeforeOpening() {
        val plan = select()
        for (invalid in listOf(plan.copy(review = null), plan.copy(tools = emptyList()))) {
            val rejected = handoff.open(invalid) as Result.Failure
            assertEquals("media.handoff-review", rejected.diagnostics.single().code)
        }
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun opensTheVerifiedSnapshotForTheExactCourseFrameAndTool() {
        val plan = select()
        val snapshot = snapshot()
        queueHandoff(terminal(snapshot))
        val opened = (handoff.open(plan) as Result.Success).value
        assertEquals(snapshot.toUri(), opened)
        assertEquals(artefactDigest(frame), artefactDigest(snapshot))
        assertEquals("savedMedia", sdkIdeText(replay.payload(1).required("selection"), "kind"))
        assertEquals(plan.tools.single().profile, sdkIdeText(replay.payload(1), "toolProfileId"))
        assertEquals(plan.review?.planRevision, sdkIdeText(replay.payload(2).required("review"), "planRevision"))
        assertEquals("course-handoff-operation", sdkIdeText(replay.payload(3).required("operation"), "operationId"))
    }

    @ParameterizedTest
    @CsvSource(
        "different tool,Sarga opened a different media selection or native tool.",
        "different status,Sarga opened a different media selection or native tool.",
        "different operation,Sarga opened a different media selection or native tool.",
        "different profile,Sarga opened a different media selection or native tool.",
        "different receipt,Sarga returned a different media receipt.",
        "different source,Sarga returned a different media receipt.",
        "changed bytes,Sarga returned an unrelated or changed native media snapshot.",
        "different directory,Sarga returned an unrelated or changed native media snapshot.",
        "linked snapshot,Sarga returned an unrelated or changed native media snapshot.",
    )
    fun refusesASnapshotThatDoesNotMatchTheApprovedHandoff(
        scenario: String,
        message: String,
    ) {
        val plan = select()
        val saved = snapshot()
        val record = terminal(saved)
        val result = record.required("result") as ObjectNode
        when (scenario) {
            "different tool" -> {
                (result.required("tool") as ObjectNode).put("profileRevision", "replaced-tool")
            }

            "different status" -> {
                result.put("openStatus", "failed")
            }

            "different operation" -> {
                result.put("operationId", "another-handoff")
            }

            "different profile" -> {
                result.put("toolProfileId", "another-profile")
            }

            "different receipt" -> {
                (result.required("receipt") as ObjectNode).put("digest", "0".repeat(64))
            }

            "different source" -> {
                val reference = result.required("selection").required("receipt") as ObjectNode
                reference.put("receiptId", "another-source")
            }

            "changed bytes" -> {
                Files.writeString(saved, "the native snapshot changed")
            }

            "different directory" -> {
                result.put("nativeUri", frame.toUri().toASCIIString())
            }

            else -> {
                val alias = Files.createSymbolicLink(saved.resolveSibling("linked-frame.png"), saved)
                result.put("nativeUri", alias.toUri().toASCIIString())
            }
        }
        queueHandoff(record)
        val rejected = assertThrows(IllegalArgumentException::class.java) { handoff.open(plan) }
        assertEquals(message, rejected.message)
    }

    @Test
    fun retainsFailureFromAnAdmittedNativeHandoff() {
        val plan = select()
        val cancelled = terminal(snapshot()).put("status", "cancelled").putNull("result")
        cancelled.putArray("diagnostics").add(captured.required("unavailable").items("prerequisites").single())
        queueHandoff(cancelled)
        val failure = handoff.open(plan) as Result.Failure
        assertEquals(sdkIdeText(cancelled.items("diagnostics").single(), "code"), failure.diagnostics.single().code)
    }

    @Test
    fun rejectsAViewerLeaseWhoseDirectoryWasReplacedByALink() {
        val plan = select()
        val original = snapshot()
        val lease = original.parent
        val elsewhere = Files.move(lease, replay.scope.root.resolve("changed-media-lease"))
        Files.createSymbolicLink(lease, elsewhere)
        queueHandoff(terminal(original))

        val denied = assertThrows(IllegalArgumentException::class.java) { handoff.open(plan) }

        assertEquals("Sarga returned an unrelated or changed native media snapshot.", denied.message)
    }

    private fun select(): MediaHandoffPlan {
        replay.respond("media.handoff.plan", captured.required("plan"))
        return (handoff.plan() as Result.Success).value
    }

    private fun snapshot(): Path {
        val lease =
            Files.createDirectories(
                replay.scope.root.resolve(".sarga/editor-handoffs/course-handoff-operation"),
            )
        return Files.copy(frame, lease.resolve("media.png"))
    }

    private fun terminal(snapshot: Path): ObjectNode {
        val plan = captured.required("plan")
        val response =
            sdkIdeJson
                .createObjectNode()
                .put("status", "ok")
                .put("type", "terminal")
                .put("operationId", "course-handoff-operation")
        val tool = plan.items("tools").single()
        val selection = plan.required("selection")
        val result =
            response
                .putObject("result")
                .put("operationId", "course-handoff-operation")
                .put("openStatus", "opened")
                .put("toolProfileId", sdkIdeText(tool, "profileId"))
                .put("nativeUri", snapshot.toUri().toASCIIString())
        result.set<JsonNode>("selection", selection.deepCopy())
        result.set<JsonNode>("receipt", selection.required("receipt").deepCopy())
        result.set<JsonNode>("tool", tool.deepCopy())
        return response
    }

    private fun queueHandoff(terminal: ObjectNode) {
        replay.respond("media.handoff.plan", captured.required("plan"))
        val accepted =
            sdkIdeJson
                .createObjectNode()
                .put("operationId", "course-handoff-operation")
                .put("status", "accepted")
        accepted
            .putObject("result")
            .put("operationId", "course-handoff-operation")
            .put("hostGeneration", "recorded-sdk-host")
            .put("admittedRevision", "course-saved-frame-review")
        replay.records("media.handoff.open", listOf(accepted), 0)
        val status = sdkIdeText(terminal, "status")
        replay.records("operation.observe", listOf(terminal), if (status == "ok") 0 else sdkIdeFailureExit(status))
    }
}
