package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

/** Replays protocol violations at the subprocess boundary. The standalone host covers normal editorial workflows. */
@EnabledOnOs(OS.MAC, OS.LINUX)
class PresentationRoutedTransportTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest
    @ValueSource(
        strings = [
            "board revision", "source digest", "board key", "entry", "entry revision",
            "multiple entries", "duplicate action", "unopened board", "exact reviewed entry",
        ],
    )
    fun acceptsOnlyNativeBindingsForTheExactReviewedEntry(scenario: String) {
        val fixture = PresentationTranscript(root)
        fixture.bindings().use { bindings ->
            val opened =
                fixture
                    .openPlan(bindings)
                    .selection.timing.board
            val board = opened.copy(entryId = "overview", entryRevision = "1".repeat(64))
            val baseKey = mapOf("libraryId" to "workshop", "moduleId" to "story", "id" to "arrival", "version" to "1.0")
            val catalogue =
                mapOf(
                    "path" to "src/main/storyboards/library.yaml",
                    "sha256" to "a".repeat(64),
                    "byteLength" to 20,
                )
            val document = mapOf("path" to "boards/arrival.yaml", "sha256" to board.sourceDigest, "byteLength" to 35)
            val entry = mapOf("entryId" to board.entryId, "entryRevision" to board.entryRevision)
            val binding =
                sdkIdeJson.valueToTree<ObjectNode>(
                    mapOf(
                        "schemaVersion" to 1,
                        "boardKey" to baseKey,
                        "boardRevision" to board.boardRevision,
                        "catalogue" to catalogue,
                        "document" to document,
                        "entries" to listOf(entry),
                        "media" to emptyMap<String, Any>(),
                    ),
                )
            when (scenario) {
                "board revision" -> {
                    binding.put("boardRevision", "0".repeat(64))
                }

                "source digest" -> {
                    (binding.required("document") as ObjectNode).put("sha256", "0".repeat(64))
                }

                "board key" -> {
                    (binding.required("boardKey") as ObjectNode).put("id", "other-board")
                }

                "entry" -> {
                    (binding.items("entries").single() as ObjectNode).put("entryId", "another-panel")
                }

                "entry revision" -> {
                    (binding.items("entries").single() as ObjectNode).put("entryRevision", "2".repeat(64))
                }

                "multiple entries" -> {
                    binding.withArray("entries").add(
                        sdkIdeJson.valueToTree<JsonNode>(entry + ("entryId" to "wide")),
                    )
                }
            }
            val action = mapOf("actionId" to "unreal.game.animatic", "boardBinding" to binding)
            val replies = if (scenario == "duplicate action") listOf(action, action) else listOf(action)
            fixture.respond("storyboards.native.bindings", 0, listOf(fixture.reply("ok", mapOf("items" to replies))))

            val selected =
                if (scenario == "unopened board") {
                    board.copy(boardRevision = null, sourceDigest = null, entryId = null, entryRevision = null)
                } else {
                    board
                }
            val result = RoutedPresentationStoryboards(bindings).nativeBindings(selected)
            if (scenario == "exact reviewed entry") {
                val resolved = result.presentationValue().getValue("unreal.game.animatic")
                assertEquals(board.sourceDigest, resolved.document.pin.sha256)
                assertEquals(board.entryRevision, resolved.entries.single().entryRevision)
            } else {
                assertEquals("PRESENTATION_RESPONSE_INVALID", diagnostic(result).code)
            }
            if (scenario == "unopened board") {
                assertEquals(1, fixture.requestCount())
            } else {
                assertEquals("overview", fixture.request(1).required("payload").requiredText("entryId"))
                assertEquals(board.boardRevision, fixture.request(1).required("scope").requiredText("expectedRevision"))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["foreign issuer", "foreign workspace", "returned receipt", "returned digest"])
    fun refusesReceiptReferencesThatCannotBeProvedByTheirOwner(scenario: String) {
        val fixture = PresentationTranscript(root)
        fixture.bindings().use { bindings ->
            val route = RoutedPresentationStoryboards(bindings)
            val reference =
                PresentationReceiptRef(
                    StoryboardReceiptOwner.PRESENTATION,
                    fixture.workspace.root,
                    "reviewed-animatic",
                    "a".repeat(64),
                )
            val receipt =
                mapOf(
                    "ownerKind" to "presentation",
                    "receiptId" to if (scenario == "returned receipt") "earlier-export" else reference.receiptId,
                    "digest" to if (scenario == "returned digest") "b".repeat(64) else reference.digest,
                )
            val ownerMatches = scenario.startsWith("returned")
            if (ownerMatches) {
                val response = fixture.reply("ok", mapOf("receipt" to receipt, "availability" to "current"))
                fixture.respond("receipts.open", 0, listOf(response))
            }
            val selected =
                when (scenario) {
                    "foreign issuer" -> reference.copy(ownerKind = StoryboardReceiptOwner.SDK)
                    "foreign workspace" -> reference.copy(workspace = root.parent.toUri())
                    else -> reference
                }

            val failed = route.openReceipt(fixture.workspace, selected)
            assertEquals("PRESENTATION_RESPONSE_INVALID", diagnostic(failed).code)
            assertEquals(if (ownerMatches) 2 else 0, fixture.requestCount())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["missing view", "foreign view", "different timeline", "changed playback"])
    fun rejectsPlaybackRepliesThatDoNotMatchTheirRequestedLease(scenario: String) {
        val fixture = PresentationTranscript(root)
        fixture.bindings().use { bindings ->
            val selection = fixture.openPlan(bindings).selection
            val route = RoutedPresentationStoryboards(bindings)
            val snapshot = playbackSnapshot(selection)
            if (scenario == "changed playback") {
                (snapshot.required("playback") as ObjectNode).put("playbackId", "other-playback")
                val response = fixture.reply("ok").set<ObjectNode>("result", snapshot)
                fixture.respond("storyboards.playback.control", 0, listOf(response))
                val reference =
                    PresentationPlaybackRef(selection.timing.board, selection.timelineDigest, "original-playback")
                val request = PresentationPlaybackRequest(reference, PresentationPlaybackCommand.Snapshot)
                assertEquals("PRESENTATION_RESPONSE_INVALID", diagnostic(route.controlPlayback(request)).code)
                return@use
            }
            val result = sdkIdeJson.createObjectNode().set<ObjectNode>("snapshot", snapshot)
            when (scenario) {
                "foreign view" -> {
                    result.put("viewUri", "http://example.invalid:8000/playback")
                }

                "different timeline" -> {
                    (snapshot.required("playback") as ObjectNode).put("timelineDigest", "a".repeat(64))
                    result.put("viewUri", "http://127.0.0.1:8000/playback")
                }
            }
            val response = fixture.reply("ok").set<ObjectNode>("result", result)
            fixture.respond("storyboards.playback.open", 0, listOf(response))
            val view = PresentationViewSelection(selection.timing.board, selection.timing, selection.timelineDigest)
            assertEquals("PRESENTATION_RESPONSE_INVALID", diagnostic(route.openView(view)).code)
            assertEquals(
                selection.timelineDigest,
                fixture.request(1).required("payload").requiredText("timelineDigest"),
            )
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["play", "pause", "close", "clearLoop", "seek", "next", "previous", "setLoop"])
    fun routesPlaybackMutationsWithTheirExactLeaseAndObservedState(kind: String) {
        val fixture = PresentationTranscript(root)
        fixture.bindings().use { bindings ->
            val selection = fixture.openPlan(bindings).selection
            val route = RoutedPresentationStoryboards(bindings)
            val start = playbackSnapshot(selection).put("tick", 4)
            val view = sdkIdeJson.createObjectNode().put("viewUri", "http://127.0.0.1:8000/playback")
            view.set<JsonNode>("snapshot", start)
            fixture.respond("storyboards.playback.open", 0, listOf(fixture.reply("ok").set<ObjectNode>("result", view)))
            val opened =
                route
                    .openView(
                        PresentationViewSelection(
                            selection.timing.board,
                            selection.timing,
                            selection.timelineDigest,
                            startTick = 4,
                        ),
                    ).presentationValue()
            val initial = checkNotNull(opened.playback)
            assertEquals(4L, initial.tick)
            assertEquals(4L, fixture.request(1).required("payload").long("startTick"))

            val selectedRange = StoryboardTickRange(4, 12)
            val command =
                when (kind) {
                    "play" -> PresentationPlaybackCommand.Play
                    "pause" -> PresentationPlaybackCommand.Pause
                    "close" -> PresentationPlaybackCommand.Close
                    "clearLoop" -> PresentationPlaybackCommand.ClearLoop
                    "seek" -> PresentationPlaybackCommand.Seek(9)
                    "next" -> PresentationPlaybackCommand.Step(next = true)
                    "previous" -> PresentationPlaybackCommand.Step(next = false)
                    else -> PresentationPlaybackCommand.SetLoop(selectedRange)
                }
            val updated = playbackSnapshot(selection).put("stateRevision", "after-control")
            when (kind) {
                "play" -> updated.put("state", "playing").put("tick", 4)
                "close" -> updated.put("state", "closed").put("tick", 4)
                "seek" -> updated.put("tick", 9)
                "next" -> updated.put("tick", 5)
                "previous" -> updated.put("tick", 3)
                "setLoop" -> updated.put("tick", 4).set<JsonNode>("loop", sdkIdeJson.valueToTree(selectedRange.wire()))
                else -> updated.put("tick", 4)
            }
            val response = fixture.reply("ok").set<ObjectNode>("result", updated)
            fixture.respond("storyboards.playback.control", 0, listOf(response))

            val result =
                route
                    .controlPlayback(
                        PresentationPlaybackRequest(initial.ref, command, initial.stateRevision),
                    ).presentationValue()
            val payload = fixture.request(2).required("payload")
            val sent = payload.required("command")
            assertEquals(initial.ref, result.ref)
            assertEquals("after-control", result.stateRevision)
            assertEquals(initial.stateRevision, payload.requiredText("expectedStateRevision"))
            assertEquals(initial.ref.playbackId, payload.required("playback").requiredText("playbackId"))
            if (kind in setOf("next", "previous")) {
                assertEquals("step", sent.requiredText("kind"))
                assertEquals(kind, sent.requiredText("direction"))
            } else {
                assertEquals(kind, sent.requiredText("kind"))
            }
            when (kind) {
                "seek" -> assertEquals(9L, sent.long("tick"))
                "setLoop" -> assertEquals(selectedRange, sent.required("range").tickRange())
            }
            assertEquals(updated.long("tick"), result.tick)
            assertEquals(selectedRange.takeIf { kind == "setLoop" }, result.loop)
            val state =
                when (kind) {
                    "play" -> PresentationPlaybackState.PLAYING
                    "close" -> PresentationPlaybackState.CLOSED
                    else -> PresentationPlaybackState.PAUSED
                }
            assertEquals(state, result.state)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["catalogue", "board entries"])
    fun rejectsRepeatedContinuationCursorsInsteadOfReopeningTheSamePage(scenario: String) {
        val fixture = PresentationTranscript(root)
        fixture.bindings().use { bindings ->
            val board =
                fixture
                    .openPlan(bindings)
                    .selection.timing.board
            val cursor = "repeated-page"
            val result =
                mapOf(
                    "revision" to board.catalogueRevision,
                    "items" to emptyList<Any>(),
                    "nextCursor" to cursor,
                )
            if (scenario == "board entries") {
                val item =
                    mapOf(
                        "boardId" to board.boardId,
                        "boardType" to "technical-design",
                        "libraryId" to "workshop",
                        "title" to "Arrival",
                        "documentUri" to root.resolve("arrival.yaml").toUri().toASCIIString(),
                        "subject" to mapOf("id" to "arrival"),
                    )
                val catalogue = mapOf("revision" to board.catalogueRevision, "items" to listOf(item))
                fixture.respond("storyboards.query", 0, listOf(fixture.reply("ok", catalogue)))
            }
            repeat(2) { fixture.respond("storyboards.query", 0, listOf(fixture.reply("ok", result))) }

            val failure = diagnostic(RoutedPresentationStoryboards(bindings).open(board))
            assertEquals("PRESENTATION_RESPONSE_INVALID", failure.code)
            assertTrue(failure.message.contains("repeated"))
            val count = if (scenario == "board entries") 4 else 3
            assertEquals(count, fixture.requestCount())
            assertEquals(cursor, fixture.request(count - 1).required("payload").requiredText("cursor"))
        }
    }

    private fun playbackSnapshot(selection: PresentationExportSelection): ObjectNode {
        val board = selection.timing.board
        val playback =
            board.wire() +
                mapOf(
                    "hostKind" to "presentation",
                    "hostGeneration" to board.session.hostGeneration,
                    "playbackId" to "original-playback",
                    "timelineDigest" to selection.timelineDigest,
                )
        return sdkIdeJson.valueToTree(
            mapOf(
                "playback" to playback,
                "state" to "paused",
                "stateRevision" to "initial",
                "clock" to mapOf("ticksPerSecond" to 240, "originTick" to 0),
                "range" to selection.selectedRange.wire(),
                "tick" to 0,
                "audioEpoch" to 0,
                "activeCues" to emptyList<Any>(),
            ),
        )
    }

    private fun diagnostic(result: Result<*>) = assertInstanceOf<Result.Failure>(result).diagnostics.single()
}
