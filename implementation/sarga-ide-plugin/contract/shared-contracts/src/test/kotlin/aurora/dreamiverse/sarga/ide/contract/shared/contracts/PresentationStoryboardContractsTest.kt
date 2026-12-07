package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PresentationStoryboardContractsTest {
    private val workspace = WorkspaceRef("course", URI.create("file:///workspaces/course/"), 4)
    private val session = PresentationSessionRef(workspace, "0.1.0", sha("Presentation manifest"), "generation-a")
    private val catalogue = PresentationBoardRef(session, "workshop/sequences/arrival/1", sha("catalogue"))
    private val source = "title: Arrival\nentries:\n  - id: landing\n    kind: panel\n"
    private val board = catalogue.copy(boardRevision = sha("Arrival revision"), sourceDigest = sha(source))
    private val entry = board.copy(entryId = "landing", entryRevision = sha("Arrival landing"))
    private val timing = PresentationTimingSelection(board, sha("Arrival timing"))
    private val timelineDigest = sha("Arrival timeline")
    private val playback = PresentationPlaybackRef(board, timelineDigest, "arrival-playback")
    private val range = StoryboardTickRange(0, 96_000)
    private val receipt = PresentationReceiptRef(
        StoryboardReceiptOwner.PRESENTATION, workspace.root, "arrival-animatic", sha("qualified Arrival clip"),
    )

    @Test
    fun catalogueSelectionsCanOpenAQualifiedBoardAndEntryInTheSameWorkspace() {
        assertNull(catalogue.boardRevision)
        assertEquals(catalogue.boardId, entry.boardId)
        assertEquals(catalogue.catalogueRevision, entry.catalogueRevision)
        assertEquals(workspace, entry.session.workspace)
        assertEquals("landing", entry.entryId)
        assertThrows<IllegalArgumentException> { catalogue.copy(boardId = "arrival") }
        assertThrows<IllegalArgumentException> { catalogue.copy(boardRevision = board.boardRevision) }
        assertThrows<IllegalArgumentException> { catalogue.copy(entryId = entry.entryId) }
        assertThrows<IllegalArgumentException> { board.copy(entryRevision = entry.entryRevision) }
    }

    @Test
    fun resolvesAWindowOfThePinnedTimelineAndPreservesOrderedCuePositions() {
        val window = StoryboardTickRange(24_000, 48_000)
        val query = PresentationTimelineQuery(timing, window, "next-window-page")
        val cue = StoryboardCuePosition("arrival-dialogue", "voice", 24_000, 12_000)
        val items = listOf(
            PresentationTimelineItem.Entry("landing", range),
            PresentationTimelineItem.Cue("landing", cue, 480),
        )
        val resolved = PresentationTimeline(
            timing, timelineDigest, StoryboardClock(48_000, 0), range, window, Page(items, null, timing.timingRevision),
        )
        assertEquals(query.window, resolved.window)
        assertEquals(board.sourceDigest, resolved.selection.board.sourceDigest)
        assertEquals(items, resolved.items.items)
        assertThrows<IllegalArgumentException> { PresentationTimingSelection(catalogue, timing.timingRevision) }
    }

    @Test
    fun aPlaybackViewCannotReuseThePreviousHostGrantOrANonLoopbackOrigin() {
        val snapshot = PresentationPlaybackSnapshot(
            playback, "1:paused", PresentationPlaybackState.PAUSED, StoryboardClock(48_000, 0),
            range, 0, null, 0, emptyList(),
        )
        val uri = URI.create("http://127.0.0.1:14328/presentation/playback/arrival")
        val view = PresentationViewRef(uri, board, snapshot)
        assertEquals(timelineDigest, view.playback?.ref?.timelineDigest)
        assertThrows<IllegalArgumentException> {
            view.copy(board = board.copy(session = session.copy(hostGeneration = "generation-b")))
        }
        for (unsafe in listOf(
            "http://127.0.0.1.example.org:14328/presentation/playback/arrival",
            "http://127.0.0.1@outside.example:14328/presentation/playback/arrival",
            "http://127.0.0.1/presentation/playback/arrival",
        )) {
            assertThrows<IllegalArgumentException> { view.copy(viewUri = URI.create(unsafe)) }
        }
        assertThrows<IllegalArgumentException> { PresentationViewSelection(board, timing, startTick = 0) }
        assertEquals(0L, PresentationViewSelection(board, timing, timelineDigest, 0).startTick)
    }

    @Test
    fun readingPlaybackCanRefreshItsRevisionButSeekingRequiresTheObservedRevision() {
        val read = PresentationPlaybackRequest(playback, PresentationPlaybackCommand.Snapshot)
        val seek = PresentationPlaybackCommand.Seek(24_000)
        assertNull(read.expectedStateRevision)
        assertThrows<IllegalArgumentException> { PresentationPlaybackRequest(playback, seek) }
        val update = PresentationPlaybackRequest(playback, seek, "1:paused")
        assertEquals(playback, update.ref)
        assertEquals("1:paused", update.expectedStateRevision)
    }

    @Test
    fun savedOutputRetainsIssuerAndDigestAcrossPresentationHostRestarts() {
        val saved = StoryboardPreviewContent(
            URI.create("file:///workspaces/course/build/presentation/animatics/arrival.mp4"),
            receipt.digest, receipt.receiptId, "mp4", receipt,
        )
        val nextHost = session.copy(hostGeneration = "generation-b")
        assertEquals(nextHost.workspace.root, saved.receipt?.workspace)
        assertNotEquals(receipt, receipt.copy(ownerKind = StoryboardReceiptOwner.SDK))
        assertThrows<IllegalArgumentException> { saved.copy(digest = sha("different clip")) }
        assertThrows<IllegalArgumentException> { saved.copy(receiptId = "previous-animatic") }
    }

    @Test
    fun exportReviewKeepsItsDestinationAndCannotBeApprovedInAnotherWorkspace() {
        val selection = PresentationExportSelection(
            timing, timelineDigest, range,
            PresentationExportEncoding("mp4", "av1", 1920, 1080, 24, 1, "aac", 48_000),
        )
        val plan = PresentationExportPlan(
            selection, "arrival-export", sha("export plan"), sha(source),
            "build/presentation/animatics/arrival.mp4", receipt.digest, StoryboardClock(48_000, 0),
        )
        val grant = ActionGrant(workspace, "export-animatic", true, plan.planRevision, "Export Arrival")
        assertEquals(receipt.digest, PresentationExportReview(plan, grant).plan.previousOutputDigest)
        assertThrows<IllegalArgumentException> {
            PresentationExportReview(plan, grant.copy(workspace = workspace.copy(id = "another-course")))
        }
    }

    @Test
    fun theNativeReviewKeepsThePortableBoardCutAndSelectedTarget() {
        val binding = BoardCutBinding(
            BoardCutKey("workshop", "sequences", "arrival", "1"), requireNotNull(board.boardRevision),
            BoardCutFile("src/main/storyboards/library.yaml", BoardCutPin(sha("arrival index"), 13)),
            BoardCutFile("arrival.yaml", BoardCutPin(sha(source), source.encodeToByteArray().size.toLong())),
            listOf(BoardCutEntry("landing", requireNotNull(entry.entryRevision), "landing-shot")),
            mapOf("media/landing.png" to BoardCutPin(sha("landing concept"), 15)),
        )
        val target = TargetRef(workspace, ":course", "editor", "sarga-main", sha("Course graph"), SourceDialect.KOTLIN)
        val selection = StoryboardNativeSelection(target, binding, "render-cutscene")
        val action = StoryboardAction(
            selection.actionId, sha("reviewed action"), binding.boardRevision, "landing-shot",
            "unreal-editor", "editor", emptyList(),
        )
        val grant = ActionGrant(workspace, "render-cutscene", true, action.revision, "Render Arrival")
        assertEquals(1, NativeStoryboardProductionRequest(selection, action, grant).selection.binding.schemaVersion)
        assertThrows<IllegalArgumentException> {
            NativeStoryboardProductionRequest(selection, action.copy(boardRevision = sha("new cut")), grant)
        }
        assertThrows<IllegalArgumentException> { binding.copy(entries = binding.entries + binding.entries.single()) }
        assertThrows<IllegalArgumentException> {
            binding.copy(media = mapOf("media/../outside.png" to binding.media.values.single()))
        }
    }

    private fun sha(value: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()))
}
