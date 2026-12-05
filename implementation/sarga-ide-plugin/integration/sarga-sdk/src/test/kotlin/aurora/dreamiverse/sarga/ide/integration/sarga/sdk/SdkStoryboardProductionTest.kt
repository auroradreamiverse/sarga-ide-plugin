package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkStoryboardProductionTest {
    @TempDir
    lateinit var root: Path

    private lateinit var fixture: SdkArrivalStoryboardEvidence
    private val wire get() = fixture.replay

    @BeforeEach
    fun loadTheActualArrivalRenderRequests() {
        fixture = SdkArrivalStoryboardEvidence(root)
    }

    @AfterEach
    fun closeWorkspaceBinding() = fixture.close()

    @ParameterizedTest
    @ValueSource(strings = ["cutscene", "animatic"])
    fun publishesOnlyTheReviewedNativeMediaReceiptAndPreservesTheExactAuthorization(kind: String) {
        val request = fixture.request(kind)
        val rows = storyboardRecords("arrival-$kind-observe.json")
        fixture.observe(kind, rows)
        val events = produce(request)
        val finished = events.last()
        val media = (finished.terminal as Result.Success).value.single()
        val expected = mediaReceipt(rows.last())
        assertEquals(OperationPhase.COMPLETED, finished.phase)
        assertEquals(sdkIdeText(expected, "digest"), media.identity)
        assertEquals(sdkIdeText(expected, "receiptId"), media.receiptId)
        assertEquals(sdkIdeText(expected, "operationId"), media.nativeOperationId)
        assertEquals(finished.operationId, media.producer)
        assertEquals("unreal.storyboard.media", media.format)
        assertEquals(listOf(media), finished.outputs)
        assertTrue(
            events.any { it.stage == kind && it.phase == OperationPhase.COMPLETED && it.outputs == listOf(media) },
        )
        assertTrue(events.any { it.snapshot == listOf(media) })
        val sent = wire.payload(1)
        val review = checkNotNull(request.action.review)
        assertEquals(review.entryIds, sent.strings("entryIds"))
        assertEquals(review.shotIds, sent.strings("shotIds"))
        assertEquals(review.sequenceId, sdkIdeText(sent, "sequenceId"))
        assertEquals(request.action.revision, sdkIdeText(sent, "actionRevision"))
        assertEquals(request.action.profile, sdkIdeText(sent, "profileId"))
        assertEquals(review.planId, sdkIdeText(sent.required("review"), "planId"))
        assertEquals(review.planRevision, sdkIdeText(sent.required("review"), "planRevision"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "board revision",
            "action",
            "profile",
            "action revision",
            "missing action revision",
            "shot",
            "duplicate shots",
        ],
    )
    fun rejectsATerminalStoryboardResultForTheWrongReview(dimension: String) {
        val request = fixture.request("cutscene")
        val rows = storyboardRecords("arrival-cutscene-observe.json")
        val result = rows.last().required("result") as ObjectNode
        val shot = result.items("shots").single() as ObjectNode
        when (dimension) {
            "board revision" -> result.put("boardRevision", "different-board")
            "action" -> result.put("actionId", "unreal.game.animatic")
            "profile" -> result.put("profileId", "preview")
            "action revision" -> result.put("actionRevision", "different-action")
            "missing action revision" -> result.remove("actionRevision")
            "shot" -> shot.put("shotId", "other-shot")
            else -> result.withArray("shots").add(shot.deepCopy())
        }
        fixture.observe("cutscene", rows)
        val ended = produce(request).last()
        assertEquals(OperationPhase.FAILED, ended.phase)
        assertEquals("sdk.operation", failure(checkNotNull(ended.terminal)))
        assertTrue(ended.outputs.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "foreign board",
            "different shot",
            "unreviewed entry",
            "other operation",
            "top profile",
            "preview profile",
            "preview revision",
            "missing preview",
            "changed digest",
        ],
    )
    fun refusesMediaThatCannotBeAttributedToTheReviewedProduction(dimension: String) {
        val original = fixture.request("animatic")
        val request =
            if (dimension ==
                "unreviewed entry"
            ) {
                original.copy(action = original.action.copy(shotId = null))
            } else {
                original
            }
        val rows = storyboardRecords("arrival-animatic-observe.json")
        val receipt = mediaReceipt(rows.last())
        val board = receipt.required("board") as ObjectNode
        val preview = board.required("preview") as ObjectNode
        when (dimension) {
            "foreign board" -> board.put("boardId", "another-board")
            "different shot", "unreviewed entry" -> board.put("shotId", "other-shot")
            "other operation" -> receipt.put("operationId", "other-operation")
            "top profile" -> receipt.put("profileId", "production")
            "preview profile" -> preview.put("profileId", "production")
            "preview revision" -> preview.put("actionRevision", "old-action")
            "missing preview" -> board.remove("preview")
            else -> receipt.put("digest", "e".repeat(64))
        }
        fixture.observe("animatic", rows)
        val ended = produce(request).last()
        assertEquals("sdk.operation", failure(checkNotNull(ended.terminal)))
        assertTrue(ended.outputs.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["failed", "cancelled"])
    fun retainsCompletedMediaWhenANativeProductionEndsWithoutATerminalReceipt(state: String) {
        val request = fixture.request("cutscene")
        val rows = storyboardRecords("arrival-cutscene-observe.json")
        val completion = rows.last()
        completion.put("status", state).remove("result")
        completion.putArray("receipts")
        completion
            .putArray("diagnostics")
            .addObject()
            .put("code", "STORYBOARD_INTERRUPTED")
            .put("message", "The production ended after reporting saved media.")
        fixture.observe("cutscene", rows)
        val finished = produce(request).last()
        val expected = if (state == "failed") OperationPhase.FAILED else OperationPhase.CANCELLED
        assertEquals(expected, finished.phase)
        assertEquals("STORYBOARD_INTERRUPTED", failure(checkNotNull(finished.terminal)))
        assertEquals("unreal.storyboard.media", finished.outputs.single().format)
    }

    @Test
    fun acceptsTheOptionalTerminalRevisionOnlyWhenANativeSequenceWasNotRequired() {
        val original = fixture.request("animatic")
        val review = checkNotNull(original.action.review).copy(sequenceId = null)
        val withoutSequence = original.copy(action = original.action.copy(review = review))
        val rows = storyboardRecords("arrival-animatic-observe.json")
        (rows.last().required("result") as ObjectNode).remove("actionRevision")
        fixture.observe("animatic", rows)
        val finished = produce(withoutSequence).last()
        assertEquals(OperationPhase.COMPLETED, finished.phase)
        assertEquals("unreal.storyboard.media", finished.outputs.single().format)
        assertTrue(finished.terminal is Result.Success)
        assertTrue(!wire.payload(1).has("sequenceId"))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun keepsLegacyApprovalBoundToTheArrivalShotOrWholeBoard(wholeBoard: Boolean) {
        val original = fixture.request("animatic")
        val shot = original.action.shotId.takeUnless { wholeBoard }
        val action = original.action.copy(shotId = shot, review = null)
        val rows = storyboardRecords("arrival-animatic-observe.json")
        val result = rows.last().required("result") as ObjectNode
        result.remove("actionRevision")
        if (wholeBoard) {
            for (row in rows) {
                for (receipt in row.items("receipts")) {
                    (receipt.get("board") as? ObjectNode)?.remove("shotId")
                }
            }
            (result.items("shots").single() as ObjectNode).putNull("shotId")
        }
        fixture.observe("animatic", rows)

        val finished = produce(original.copy(action = action)).last()
        val output = (finished.terminal as Result.Success).value.single()
        assertEquals(mediaReceipt(rows.last()).required("receiptId").asText(), output.receiptId)
        val sent = wire.payload(1)
        assertEquals(listOfNotNull(shot), sent.strings("shotIds"))
        assertEquals(action.id, sdkIdeText(sent.required("review"), "planId"))
        assertEquals(action.revision, sdkIdeText(sent.required("review"), "planRevision"))
        for (field in listOf("entryIds", "sequenceId", "actionRevision")) {
            assertTrue(!sent.has(field))
        }
    }

    @Test
    fun doesNotOfferNativeLogsAsStoryboardMedia() {
        val request = fixture.request("animatic")
        val rows = storyboardRecords("arrival-animatic-observe.json")
        for (row in rows) {
            val logs = row.items("receipts").filter { !it.hasNonNull("board") }
            val receipts = row.putArray("receipts")
            logs.forEach { receipts.add(it) }
        }
        fixture.observe("animatic", rows)
        val ended = produce(request).last()
        assertEquals("storyboard.output-missing", failure(checkNotNull(ended.terminal)))
        assertTrue(ended.outputs.isEmpty())
    }

    @Test
    fun forwardsTheNativeAdmissionDenialBeforeObservingAnyProduction() {
        val request = fixture.request("animatic")
        wire.fail("storyboards.produce", "STORYBOARD_PRODUCTION_STALE")
        val ended = produce(request).last()
        assertEquals("STORYBOARD_PRODUCTION_STALE", failure(checkNotNull(ended.terminal)))
        assertEquals(2L, wire.requestCount())
        assertTrue(ended.outputs.isEmpty())
    }

    @Test
    fun refusesUnapprovedProductionAndTheGenericRunForAnSdkBoard() {
        val request = fixture.request("cutscene")
        val untrusted = produce(request.copy(grant = request.grant.copy(trusted = false))).last()
        val run =
            fixture.storyboards
                .run(request.board, request.grant)
                .events()
                .use { it.toList().last() }
        val foreign = request.board.copy(uri = URI("file:///recorded/arrival/not-a-board"))
        val unsupported = produce(request.copy(board = foreign)).last()
        assertEquals("storyboard.unapproved", failure(checkNotNull(untrusted.terminal)))
        assertEquals("storyboard.action-required", failure(checkNotNull(run.terminal)))
        assertEquals("sdk.unsupported", failure(checkNotNull(unsupported.terminal)))
        assertEquals(1L, wire.requestCount())
        assertTrue(untrusted.outputs.isEmpty())
    }

    @ParameterizedTest
    @CsvSource(
        "running,RUNNING",
        "completed,COMPLETED",
        "reused,REUSED",
        "unexecuted,SKIPPED",
        "failed,FAILED",
        "cancelled,CANCELLED",
    )
    fun reportsTheNativePhaseOfAnArrivalProductionStage(
        state: String,
        expected: OperationPhase,
    ) {
        val request = fixture.request("cutscene")
        val wireRecords = storyboardRecords("arrival-cutscene-observe.json")
        val stage = wireRecords.first().put("state", state)
        val stageId = sdkIdeText(stage, "stageId")
        fixture.observe("cutscene", wireRecords)

        val events = produce(request)

        assertEquals(expected, events.first { it.stage == stageId }.phase)
        assertEquals(OperationPhase.COMPLETED, events.last().phase)
        assertEquals(
            "unreal.storyboard.media",
            events
                .last()
                .outputs
                .single()
                .format,
        )
    }

    @Test
    fun refusesToProjectAnUnknownNativeStoryboardStageState() {
        val request = fixture.request("animatic")
        val wireRecords = storyboardRecords("arrival-animatic-observe.json")
        wireRecords.first().put("state", "unrecognized")
        fixture.observe("animatic", wireRecords)

        val terminal = produce(request).last()

        assertEquals(OperationPhase.FAILED, terminal.phase)
        val diagnostic = (terminal.terminal as Result.Failure).diagnostics.single()
        assertEquals("sdk.operation", diagnostic.code)
        assertEquals("Sarga returned an unknown storyboard production stage state: unrecognized.", diagnostic.message)
        assertTrue(terminal.outputs.isEmpty())
    }

    @Test
    fun doesNotAdmitTheReviewedArrivalProductionWhenItsProjectCloses() {
        val request = fixture.request("cutscene")
        java.nio.file.Files
            .delete(wire.scope.root.resolve("sarga.project.json"))

        val terminal = produce(request).last()

        assertEquals("sdk.unsupported", failure(checkNotNull(terminal.terminal)))
        assertTrue(terminal.outputs.isEmpty())
        assertEquals(1L, wire.requestCount())
    }

    private fun produce(request: StoryboardProductionRequest): List<OperationEvent<List<ArtefactRef>>> =
        fixture.storyboards
            .produce(request)
            .events()
            .use { it.toList() }

    private fun mediaReceipt(event: ObjectNode): ObjectNode =
        event.items("receipts").single { it.hasNonNull("board") } as ObjectNode

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
}
