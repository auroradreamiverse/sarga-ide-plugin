package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportEncoding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimeline
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Duration

class PresentationStoryboardScopeTest {
    private val workspace = WorkspaceRef("observatory", URI("file:///workspaces/observatory/"), 9)
    private val host = PresentationSessionRef(workspace, "0.1.0", "a".repeat(64), "observatory-session")
    private val catalogue = PresentationBoardRef(host, "observatory/cinematics/handoff/1.0", "catalogue-v2")
    private val board = catalogue.copy(boardRevision = "b".repeat(64), sourceDigest = "c".repeat(64))
    private val timing = PresentationTimingSelection(board, "d".repeat(64))
    private val digest = "e".repeat(64)
    private val clock = StoryboardClock(240, 0)
    private val range = StoryboardTickRange(0, 240)
    private val clips =
        listOf(
            PresentationTimelineItem.Entry("opening", StoryboardTickRange(0, 120)),
            PresentationTimelineItem.Entry("handoff", StoryboardTickRange(120, 240)),
        )
    private val artefact =
        ArtefactRef(
            workspace.root.resolve("src/main/storyboards/observatory/board.yaml"),
            "yaml",
            requireNotNull(board.sourceDigest),
            null,
            null,
            null,
        )
    private val view =
        StoryboardView(
            artefact,
            "Observatory handoff",
            requireNotNull(board.boardRevision),
            clips.mapIndexed { index, clip ->
                StoryboardShot(
                    clip.entryId,
                    clip.entryId,
                    index,
                    null,
                    null,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    null,
                )
            },
            emptyList(),
            presentationBoard = board,
            presentationTiming = timing,
        )
    private val terminalReceipt =
        PresentationReceiptRef(
            StoryboardReceiptOwner.PRESENTATION,
            workspace.root,
            "observatory-animatic",
            "f".repeat(64),
        )
    private val encoding = PresentationExportEncoding("mp4", "av1", 1920, 1080, 24, 1, null, null)
    private val export = PresentationExportSelection(timing, digest, range, encoding, "build/observatory.mp4")
    private val plan =
        PresentationExportPlan(export, "animatic-review", "revision-9", digest, export.destination, null, clock)
    private val grant = ActionGrant(workspace, "export-animatic", true, plan.planRevision, "Export Observatory")
    private val playback = PresentationPlaybackRef(board, digest, "observatory-playback")
    private val playing =
        PresentationPlaybackSnapshot(
            playback,
            "1:paused",
            PresentationPlaybackState.PAUSED,
            clock,
            range,
            0,
            null,
            0,
            emptyList(),
        )
    private val uri = URI("http://127.0.0.1:14328/presentation/observatory")

    @Test
    fun usesTheExactBoardAndRejectsCatalogueAndEntryChanges() {
        val provider = Boundary()
        val service = service(provider)
        assertEquals(catalogue, value(service.boards(workspace, null)).items.single().presentationBoard)
        assertEquals(board, value(service.open(catalogue)).presentationBoard)
        assertEquals("handoff", value(service.shot(catalogue, "handoff")).id)
        assertEquals("opening", value(service.shot(board, "opening")).id)
        assertFailure("storyboard.shot", service.shot(board, ""))
        assertFailure("storyboard.shot", service.shot(board, "missing"))
        assertFailure("storyboard.presentation-scope", service.boards(workspace.copy(revision = 8), null))
        provider.catalogueRevision = ""
        assertFailure("storyboard.presentation-scope", service.boards(workspace, null))
        provider.catalogueRevision = "earlier"
        assertFailure("storyboard.presentation-scope", service.boards(workspace, null))
        val changedSelections =
            listOf(
                board.copy(session = host.copy(hostGeneration = "previous-session")),
                board.copy(boardId = "observatory/cinematics/arrival/1.0"),
                board.copy(catalogueRevision = "previous-catalogue"),
                board.copy(boardRevision = "8".repeat(64)),
                board.copy(sourceDigest = "9".repeat(64)),
                board.copy(entryId = "opening"),
                catalogue,
                null,
            )
        for (changed in changedSelections) {
            provider.opened = {
                Result.success(
                    view.copy(
                        revision = changed?.boardRevision ?: view.revision,
                        presentationBoard = changed,
                        presentationTiming = null,
                    ),
                )
            }
            assertFailure("storyboard.presentation-scope", service.open(board))
        }
        val entry = board.copy(entryId = "opening", entryRevision = "8".repeat(64))
        provider.opened = {
            Result.success(
                view.copy(presentationBoard = entry.copy(entryRevision = "9".repeat(64)), presentationTiming = null),
            )
        }
        assertFailure("storyboard.presentation-scope", service.shot(entry, "opening"))
        provider.opened = { storyboardFailure("STORYBOARD_ENTRY_NOT_FOUND", "Missing entry.") }
        assertFailure("STORYBOARD_ENTRY_NOT_FOUND", service.shot(board, "missing"))
        assertFailure("STORYBOARD_ENTRY_NOT_FOUND", service.shot(catalogue, "missing"))
        assertFailure("STORYBOARD_ENTRY_NOT_FOUND", service.shotAt(board, Duration.ZERO))
    }

    @Test
    fun resolvesHalfOpenTimingsAcrossPagesAndRejectsAChangedSecondPage() {
        val provider = Boundary()
        val service = service(provider)
        assertEquals("opening", value(service.shotAt(board, Duration.ofMillis(499))).id)
        assertEquals("handoff", value(service.shotAt(board, Duration.ofMillis(500))).id)
        assertFailure("storyboard.time", service.shotAt(board, Duration.ofSeconds(1)))
        assertFailure("storyboard.time", service.shotAt(board, Duration.ofMillis(-1)))
        assertFailure("storyboard.time", service.shotAt(board, Duration.ofSeconds(Long.MAX_VALUE)))
        val first = page(PresentationTimelineQuery(timing))
        val second = page(PresentationTimelineQuery(timing, cursor = "handoff-page"))
        val incompatible =
            listOf(
                second.copy(timelineDigest = "9".repeat(64)),
                second.copy(clock = StoryboardClock(240, 1)),
                second.copy(range = StoryboardTickRange(0, 241)),
                second.copy(items = second.items.copy(revision = "later")),
                second.copy(items = second.items.copy(next = "handoff-page")),
            )
        for (replacement in incompatible) {
            provider.pages = { Result.success(if (it.cursor == null) first else replacement) }
            assertFailure("storyboard.presentation-scope", service.shotAt(board, Duration.ofMillis(500)))
        }
        provider.pages = { storyboardFailure("STORYBOARD_TIMING_STALE", "The timeline changed.") }
        assertFailure("STORYBOARD_TIMING_STALE", service.shotAt(board, Duration.ZERO))
        provider.pages = { query ->
            val original = page(query)
            Result.success(
                original.copy(
                    items =
                        Page(
                            listOf(clips[0], clips[1].copy(range = StoryboardTickRange(100, 240))),
                            null,
                            original.items.revision,
                        ),
                ),
            )
        }
        assertFailure("storyboard.time-ambiguous", service.shotAt(board, Duration.ofMillis(499)))
        provider.opened = { Result.success(view.copy(presentationTiming = null)) }
        assertFailure("storyboard.timeline-unavailable", service.shotAt(board, Duration.ZERO))
    }

    @Test
    fun validatesTheExactViewPlaybackAndExportSelections() {
        val provider = Boundary()
        val service = service(provider)
        val still = PresentationViewSelection(board)
        val playbackSelection = PresentationViewSelection(board, timing, digest)
        val playbackRequest = PresentationPlaybackRequest(playback, PresentationPlaybackCommand.Snapshot)
        assertEquals(uri, value(service.openView(still)).viewUri)
        assertEquals(playing, value(service.openView(playbackSelection)).playback)
        assertEquals(playing, value(service.controlPlayback(playbackRequest)))
        assertEquals(plan, value(service.exportPlan(export)))

        assertFailure(
            "storyboard.presentation-scope",
            service.openView(playbackSelection.copy(timelineDigest = "9".repeat(64))),
        )
        assertFailure(
            "storyboard.presentation-scope",
            service.controlPlayback(playbackRequest.copy(ref = playback.copy(playbackId = "other"))),
        )
        assertFailure("storyboard.presentation-scope", service.exportPlan(export.copy(destination = "build/other.mp4")))
        val window = PresentationTimelineQuery(timing, window = StoryboardTickRange(0, 120))
        provider.pages = { Result.success(page(it.copy(window = null))) }
        assertFailure("storyboard.presentation-scope", service.timeline(window))
        provider.pages = { Result.success(page(it.copy(selection = timing.copy(timingRevision = "9".repeat(64))))) }
        assertFailure("storyboard.presentation-scope", service.timeline(window))
        provider.exported = plan.copy(destination = "build/unreviewed.mp4")
        assertFailure("storyboard.presentation-scope", service.exportPlan(export))
    }

    @Test
    fun exportRejectsUnreviewedAndForeignReceiptSequences() {
        val provider = Boundary()
        val service = service(provider)
        for (invalid in listOf(
            grant.copy(trusted = false),
            grant.copy(action = "play"),
            grant.copy(confirmation = ""),
            grant.copy(selectionFingerprint = "earlier-review"),
        )) {
            assertFailure("storyboard.unapproved", terminal(service.export(PresentationExportReview(plan, invalid))))
        }
        val review = PresentationExportReview(plan, grant)
        assertEquals(terminalReceipt, value(terminal(service.export(review))))

        for (badEvent in listOf(
            finished(terminalReceipt).copy(operationId = "foreign-operation"),
            finished(terminalReceipt).copy(sequence = 1),
            finished(terminalReceipt.copy(ownerKind = StoryboardReceiptOwner.SDK)),
            finished(terminalReceipt.copy(workspace = URI("file:///workspaces/foreign/"))),
        )) {
            provider.terminalEvent = badEvent
            assertFailure("storyboard.export-output", terminal(service.export(review)))
        }
    }

    private fun service(provider: Boundary) = PresentationStoryboardService(provider, ShotSelection())

    private fun page(query: PresentationTimelineQuery): PresentationTimeline {
        val items = if (query.cursor == null) listOf(clips[0]) else listOf(clips[1])
        val next = if (query.cursor == null) "handoff-page" else null
        return PresentationTimeline(
            query.selection,
            digest,
            clock,
            range,
            query.window,
            Page(items, next, "timeline-v2"),
        )
    }

    private fun finished(receipt: PresentationReceiptRef) =
        OperationEvent(
            "animatic",
            2,
            "export",
            OperationPhase.COMPLETED,
            100,
            emptyList(),
            emptyList(),
            Result.success(receipt),
        )

    private fun terminal(operation: Operation<PresentationReceiptRef>): Result<PresentationReceiptRef> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> value(result: Result<T>): T = (result as Result.Success<T>).value

    private fun assertFailure(
        code: String,
        result: Result<*>,
    ) {
        assertEquals(code, assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code)
    }

    private inner class Boundary : PresentationStoryboardAccess {
        var catalogueRevision = catalogue.catalogueRevision
        var opened: (PresentationBoardRef) -> Result<StoryboardView> = { request ->
            val selected = board.copy(entryId = request.entryId)
            Result.success(
                view.copy(
                    presentationBoard = selected,
                    presentationTiming =
                        timing.takeIf {
                            request.entryId ==
                                null
                        },
                ),
            )
        }
        var pages: (PresentationTimelineQuery) -> Result<PresentationTimeline> = { Result.success(page(it)) }
        var terminalEvent = finished(terminalReceipt)
        var exported = plan

        override fun boards(
            workspace: WorkspaceRef,
            cursor: String?,
        ) = Result.success(
            Page(
                listOf(view.copy(presentationBoard = catalogue, presentationTiming = null)),
                null,
                catalogueRevision,
            ),
        )

        override fun open(board: PresentationBoardRef) = opened(board)

        override fun resolveTimeline(query: PresentationTimelineQuery) = pages(query)

        override fun openView(selection: PresentationViewSelection) =
            Result.success(PresentationViewRef(uri, board, playing.takeIf { selection.timing != null }))

        override fun controlPlayback(request: PresentationPlaybackRequest) = Result.success(playing)

        override fun exportPlan(selection: PresentationExportSelection) = Result.success(exported)

        override fun openReceipt(
            workspace: WorkspaceRef,
            ref: PresentationReceiptRef,
        ) = error("Unexpected receipt route")

        override fun nativeBindings(board: PresentationBoardRef) = error("Unexpected native binding route")

        override fun export(review: PresentationExportReview) =
            object : Operation<PresentationReceiptRef> {
                override val id = "animatic"

                override fun events() =
                    java.util.stream.Stream.of(
                        OperationEvent(id, 1, "export", OperationPhase.RUNNING, 0, emptyList(), emptyList(), null),
                        terminalEvent,
                    )

                override fun cancel() = Result.success(Unit)
            }
    }
}
