package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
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
