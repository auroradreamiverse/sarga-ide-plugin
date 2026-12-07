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
        assertEquals("next-window-page", query.cursor)
        assertEquals(timing, query.selection)
        assertEquals(board.sourceDigest, resolved.selection.board.sourceDigest)
        assertEquals(items, resolved.items.items)
        val panel = resolved.items.items.filterIsInstance<PresentationTimelineItem.Entry>().single()
        val dialogue = resolved.items.items.filterIsInstance<PresentationTimelineItem.Cue>().single()
        assertEquals(panel.entryId, dialogue.entryId)
        assertEquals(2 * resolved.clock.ticksPerSecond, resolved.range.endExclusive - resolved.range.start)
        assertEquals(range, panel.range)
        assertEquals(timelineDigest, resolved.timelineDigest)
        assertEquals(window.start, dialogue.position.tick)
        assertEquals(480L, dialogue.sourceStartTick)
        assertThrows<IllegalArgumentException> { PresentationTimingSelection(catalogue, timing.timingRevision) }
        assertThrows<IllegalArgumentException> { resolved.copy(timelineDigest = "unresolved") }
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
        assertEquals(receipt.receiptId, saved.copy(receiptId = null).receipt?.receiptId)
        assertNotEquals(receipt, receipt.copy(ownerKind = StoryboardReceiptOwner.SDK))
        assertThrows<IllegalArgumentException> { saved.copy(digest = sha("different clip")) }
        assertThrows<IllegalArgumentException> { saved.copy(receiptId = "previous-animatic") }
    }

    @Test
    fun exportReviewKeepsItsDestinationAndCannotBeApprovedInAnotherWorkspace() {
        val selection = PresentationExportSelection(
            timing, timelineDigest, range,
            PresentationExportEncoding("mp4", "av1", 1920, 1080, 24, 1, "aac", 48_000),
            "build/presentation/animatics/arrival.mp4",
        )
        val plan = PresentationExportPlan(
            selection, "arrival-export", sha("export plan"), sha(source),
            "build/presentation/animatics/arrival.mp4", receipt.digest, StoryboardClock(48_000, 0),
        )
        val grant = ActionGrant(workspace, "export-animatic", true, plan.planRevision, "Export Arrival")
        assertEquals(receipt.digest, PresentationExportReview(plan, grant).plan.previousOutputDigest)
        assertEquals(plan.planRevision, PresentationExportReview(plan, grant).grant.selectionFingerprint)
        assertThrows<IllegalArgumentException> {
            PresentationExportReview(plan, grant.copy(workspace = workspace.copy(id = "another-course")))
        }
    }

    @Test
    fun portableBoardCutsPreserveTheExactAuthoredInputWithoutHostState() {
        val binding = BoardCutBinding(
            BoardCutKey("workshop", "sequences", "arrival", "1"), requireNotNull(board.boardRevision),
            BoardCutFile("src/main/storyboards/library.yaml", BoardCutPin(sha("arrival index"), 13)),
            BoardCutFile("arrival.yaml", BoardCutPin(sha(source), source.encodeToByteArray().size.toLong())),
            listOf(BoardCutEntry("landing", requireNotNull(entry.entryRevision), "landing-shot")),
            mapOf("media/landing.png" to BoardCutPin(sha("landing concept"), 15)),
        )
        assertEquals(1, binding.schemaVersion)
        assertEquals(board.sourceDigest, binding.document.pin.sha256)
        assertEquals(entry.entryRevision, binding.entries.single().entryRevision)
        assertThrows<IllegalArgumentException> { binding.copy(entries = binding.entries + binding.entries.single()) }
        assertThrows<IllegalArgumentException> {
            binding.copy(media = mapOf("media/../outside.png" to binding.media.values.single()))
        }
    }

    @Test
    fun documentAndEntrySelectionsRequireTheAdvertisedRevisions() {
        assertThrows<IllegalArgumentException> { session.copy(presentationRevision = "") }
        assertThrows<IllegalArgumentException> { session.copy(hostGeneration = "") }
        assertThrows<IllegalArgumentException> { session.copy(manifestDigest = "0".repeat(63)) }
        assertThrows<IllegalArgumentException> { catalogue.copy(boardId = "workshop//arrival/1") }
        assertThrows<IllegalArgumentException> { catalogue.copy(catalogueRevision = "") }
        assertThrows<IllegalArgumentException> { catalogue.copy(sourceDigest = board.sourceDigest) }
        assertThrows<IllegalArgumentException> { board.copy(boardRevision = "g".repeat(64)) }
        assertThrows<IllegalArgumentException> { board.copy(sourceDigest = "F".repeat(64)) }
        assertThrows<IllegalArgumentException> { entry.copy(entryId = "") }
        assertThrows<IllegalArgumentException> { entry.copy(entryRevision = "landing") }
        assertThrows<IllegalArgumentException> { timing.copy(timingRevision = "pending") }

        val sourceUri = workspace.root.resolve("src/main/storyboards/arrival.yaml")
        val authored = ArtefactRef(sourceUri, "yaml", requireNotNull(board.sourceDigest), null, null, null)
        val cover = ArtefactRef(workspace.root.resolve("media/landing.png"), "png", sha("landing concept"), null, null, null)
        val cue = StoryboardCuePosition("landing-dialogue", "voice", 24_000)
        val shot = StoryboardShot(
            "landing-shot", "Landing", 1, null, null, emptyList(), emptyList(), listOf(cover), null,
            resolvedRange = range, resolvedCues = listOf(cue), panelId = "landing",
            notes = mapOf("camera" to "Hold on touchdown"), dialogueLinkIds = listOf(cue.cueId),
        )
        val view = StoryboardView(
            authored, "Arrival", requireNotNull(board.boardRevision), listOf(shot), emptyList(),
            thumbnail = cover,
            description = "The beacon crew reaches the training course.",
            presentationBoard = board,
            presentationTiming = timing,
            presentationPreviews = listOf(PresentationPreviewLink(receipt, board, entry.entryId)),
            nativeStoryboardActions = mapOf("arrival-cutscene" to listOf("landing")),
        )
        assertEquals(sourceUri, view.board.uri)
        assertEquals("Arrival", view.title)
        assertEquals("The beacon crew reaches the training course.", view.description)
        assertEquals(cover, view.thumbnail)
        assertEquals(board, view.presentationBoard)
        assertNull(view.sdkIdentity)
        assertNull(view.timing)
        assertEquals(emptyList<SavedStoryboardPreview>(), view.savedPreviews)
        val selected = view.shots.single { it.panelId == view.presentationPreviews.single().entryId }
        assertEquals(listOf(selected.panelId), view.nativeStoryboardActions.getValue("arrival-cutscene"))
        assertEquals(range, selected.resolvedRange)
        assertEquals(cue.cueId, selected.resolvedCues.single().cueId)
        assertEquals(listOf(cue.cueId), selected.dialogueLinkIds)
        assertEquals("Hold on touchdown", selected.notes["camera"])
        assertEquals(emptyList<SavedStoryboardPreview>(), selected.savedPreviews)
        assertEquals("workshop/sequences/arrival/1", view.presentationTiming?.board?.boardId)
        assertThrows<IllegalArgumentException> { view.copy(revision = sha("earlier board")) }
        assertThrows<IllegalArgumentException> { view.copy(presentationTiming = timing.copy(board = entry)) }
    }

    @Test
    fun playbackGrantsRequireAnExactTimelineAndKeepTheHostAudioState() {
        val uri = URI.create("http://[::1]:14328/presentation/playback/arrival")
        val audio = PresentationActiveCue("landing-dialogue", "voice", 24_000, 0.75)
        val playing = PresentationPlaybackSnapshot(
            playback, "2:playing", PresentationPlaybackState.PLAYING, StoryboardClock(48_000, 0),
            range, 24_000, StoryboardTickRange(24_000, 48_000), 2, listOf(audio),
        )
        val opened = PresentationViewRef(uri, board, playing)
        assertEquals(audio, opened.playback?.activeCues?.single())
        assertEquals(2L, opened.playback?.audioEpoch)
        assertEquals(uri, opened.viewUri)
        assertEquals(PresentationPlaybackState.PLAYING, playing.state)
        assertEquals(playing.clock.ticksPerSecond / 2, playing.tick)
        assertEquals(range, playing.range)
        assertEquals("arrival-playback", playing.ref.playbackId)
        val active = playing.activeCues.single()
        assertEquals("landing-dialogue", active.cueId)
        assertEquals("voice", active.trackId)
        assertEquals(playing.tick, active.sourceTick)
        assertEquals(0.75, active.effectiveGain)
        assertEquals(board, PresentationViewRef(uri, board).board)
        assertNull(PresentationViewSelection(board).timing)
        val viewSelection = PresentationViewSelection(board, timing, timelineDigest)
        assertEquals(timing, viewSelection.timing)
        assertEquals(playing.ref.board, viewSelection.board)
        assertEquals(playing.ref.timelineDigest, viewSelection.timelineDigest)
        assertThrows<IllegalArgumentException> { PresentationViewRef(uri, catalogue) }
        assertThrows<IllegalArgumentException> { playback.copy(board = catalogue) }
        assertThrows<IllegalArgumentException> { playback.copy(timelineDigest = "latest") }
        assertThrows<IllegalArgumentException> { playback.copy(playbackId = "") }
        assertThrows<IllegalArgumentException> { playing.copy(stateRevision = "") }
        assertThrows<IllegalArgumentException> { playing.copy(audioEpoch = -1) }
        assertThrows<IllegalArgumentException> { PresentationViewSelection(catalogue) }
        assertThrows<IllegalArgumentException> { PresentationViewSelection(board, timing.copy(board = entry), timelineDigest) }
        assertThrows<IllegalArgumentException> { PresentationViewSelection(board, timing) }
        assertThrows<IllegalArgumentException> { PresentationViewSelection(board, timelineDigest = timelineDigest) }
        assertThrows<IllegalArgumentException> { PresentationViewSelection(board, timing, "latest") }
        assertThrows<IllegalArgumentException> {
            PresentationPlaybackRequest(playback, PresentationPlaybackCommand.Snapshot, "")
        }
        for (invalidUri in listOf(
            "https://127.0.0.1:14328/presentation/playback/arrival",
            "http://review@127.0.0.1:14328/presentation/playback/arrival",
            "http://127.0.0.1:14328/presentation/playback/arrival#old",
            "http://127.0.0.1:65536/presentation/playback/arrival",
        )) {
            assertThrows<IllegalArgumentException> { opened.copy(viewUri = URI.create(invalidUri)) }
        }
        val controls = listOf(
            PresentationPlaybackCommand.Play, PresentationPlaybackCommand.Pause, PresentationPlaybackCommand.Close,
            PresentationPlaybackCommand.ClearLoop, PresentationPlaybackCommand.Step(next = true),
            PresentationPlaybackCommand.SetLoop(requireNotNull(playing.loop)),
        )
        for (command in controls) {
            assertThrows<IllegalArgumentException> { PresentationPlaybackRequest(playback, command) }
            assertEquals(command, PresentationPlaybackRequest(playback, command, playing.stateRevision).command)
        }
    }

    @Test
    fun receiptReopenPreservesIssuerAndUnavailableOutputDiagnostics() {
        val uri = URI.create("http://127.0.0.1:14328/presentation/output/arrival")
        val diagnostic = Diagnostic("OUTPUT_STALE", "warning", "Arrival export has changed", null, null, null)
        val preview = PresentationReceiptView(receipt, uri, "current")
        val stale = PresentationReceiptView(receipt, null, "stale", listOf(diagnostic))
        val missing = PresentationReceiptView(receipt, null, "missing")
        val query = StoryboardReceiptQuery(workspace, receipt)
        assertEquals(query.workspace.root, query.ref.workspace)
        assertNull(query.target)
        assertEquals(query.ref, StoryboardReceiptOutput.Presentation(preview).view.receipt)
        assertEquals(diagnostic, stale.diagnostics.single())
        assertEquals("stale", stale.availability)
        assertNull(missing.viewUri)
        val link = PresentationPreviewLink(receipt, board, entry.entryId)
        assertEquals(entry.entryId, link.entryId)
        assertEquals(entry.boardId, link.board.boardId)
        assertEquals(query.ref, link.receipt)
        assertThrows<IllegalArgumentException> { preview.copy(viewUri = null) }
        assertThrows<IllegalArgumentException> { preview.copy(availability = "missing") }
        assertThrows<IllegalArgumentException> { stale.copy(availability = "loading") }
        assertThrows<IllegalArgumentException> { receipt.copy(workspace = uri) }
        assertThrows<IllegalArgumentException> { receipt.copy(workspace = URI.create("file:relative")) }
        assertThrows<IllegalArgumentException> { receipt.copy(receiptId = "") }
        assertThrows<IllegalArgumentException> { receipt.copy(digest = "latest") }
        val nativeReceipt = receipt.copy(ownerKind = StoryboardReceiptOwner.SDK)
        assertEquals("sdk", nativeReceipt.ownerKind.wireId)
        assertEquals("presentation", preview.receipt.ownerKind.wireId)
        val native = ArtefactRef(
            workspace.root.resolve("build/unreal/arrival.mp4"), "mp4", nativeReceipt.digest, null, null, null,
            receiptId = nativeReceipt.receiptId, storyboardReceipt = nativeReceipt,
        )
        assertEquals(nativeReceipt, StoryboardReceiptOutput.Sdk(native).artefact.storyboardReceipt)
        assertThrows<IllegalArgumentException> { native.copy(identity = sha("different bytes")) }
        assertThrows<IllegalArgumentException> { native.copy(receiptId = "older-output") }
    }

    @Test
    fun exportReviewValidatesEncodingAndReplacementEvidence() {
        val videoOnly = PresentationExportEncoding("mp4", "av1", 1920, 1080, 24, 1, null, null)
        val output = "build/presentation/animatics/arrival.mp4"
        val selection = PresentationExportSelection(timing, timelineDigest, range, videoOnly, output)
        val plan = PresentationExportPlan(
            selection, "arrival-export", sha("export plan"), sha(source), output, null, StoryboardClock(48_000, 0),
        )
        val durationTicks = plan.selection.selectedRange.endExclusive - plan.selection.selectedRange.start
        val frameCount = durationTicks * plan.selection.encoding.rateNumerator /
            (plan.clock.ticksPerSecond * plan.selection.encoding.rateDenominator)
        assertEquals(48L, frameCount)
        assertEquals(output, plan.destination)
        assertEquals(plan.selection.destination, plan.destination)
        assertEquals(timelineDigest, plan.selection.timelineDigest)
        assertEquals("arrival-export", plan.planId)
        assertEquals(board.sourceDigest, plan.inputDigest)
        assertEquals(16 * plan.selection.encoding.height, 9 * plan.selection.encoding.width)
        assertEquals("mp4", plan.selection.encoding.container)
        assertEquals("av1", plan.selection.encoding.videoCodec)
        assertNull(plan.selection.encoding.audioCodec)
        assertNull(plan.previousOutputDigest)
        assertNull(plan.selection.encoding.audioSampleRate)
        assertThrows<IllegalArgumentException> { selection.copy(timelineDigest = "latest") }
        assertThrows<IllegalArgumentException> { selection.copy(destination = "") }
        assertThrows<IllegalArgumentException> { plan.copy(planId = "") }
        assertThrows<IllegalArgumentException> { plan.copy(planRevision = "") }
        assertThrows<IllegalArgumentException> { plan.copy(inputDigest = "latest") }
        assertThrows<IllegalArgumentException> { plan.copy(destination = "") }
        assertThrows<IllegalArgumentException> { plan.copy(previousOutputDigest = "unknown") }
        val invalidEncodings: List<() -> PresentationExportEncoding> = listOf(
            { videoOnly.copy(container = "") },
            { videoOnly.copy(videoCodec = "") },
            { videoOnly.copy(width = 0) },
            { videoOnly.copy(height = 0) },
            { videoOnly.copy(rateNumerator = 0) },
            { videoOnly.copy(rateDenominator = 0) },
            { videoOnly.copy(audioCodec = "aac") },
            { videoOnly.copy(audioSampleRate = 48_000) },
            { videoOnly.copy(audioCodec = "", audioSampleRate = 48_000) },
            { videoOnly.copy(audioCodec = "aac", audioSampleRate = 0) },
        )
        for (invalid in invalidEncodings) {
            assertThrows<IllegalArgumentException> { invalid() }
        }
    }

    @Test
    fun portableCutsRejectPathsAndPinsOutsideTheReviewedBoard() {
        val pin = BoardCutPin(sha(source), source.encodeToByteArray().size.toLong())
        val cutKey = BoardCutKey("workshop", "sequences", "arrival", "1")
        val clip = BoardCutReceipt(receipt.receiptId, receipt.digest)
        val cut = BoardCutBinding(
            cutKey, requireNotNull(board.boardRevision), BoardCutFile("src/main/storyboards/library.yaml", pin),
            BoardCutFile("arrival.yaml", pin), listOf(BoardCutEntry("landing", requireNotNull(entry.entryRevision))),
            mapOf("media/landing.png" to pin), clip,
        )
        assertEquals("arrival", cut.boardKey.id)
        val qualified = listOf(cut.boardKey.libraryId, cut.boardKey.moduleId, cut.boardKey.id, cut.boardKey.version)
        assertEquals(board.boardId, qualified.joinToString("/"))
        assertEquals(board.boardRevision, cut.boardRevision)
        assertEquals("src/main/storyboards/library.yaml", cut.catalogue.path)
        assertEquals(clip.receiptId, cut.retained?.receiptId)
        assertThrows<IllegalArgumentException> { cut.copy(boardRevision = "unreviewed") }
        assertThrows<IllegalArgumentException> { cut.copy(catalogue = cut.document) }
        assertThrows<IllegalArgumentException> { cut.copy(media = mapOf("landing.png" to pin)) }
        assertThrows<IllegalArgumentException> { cutKey.copy(id = "") }
        assertThrows<IllegalArgumentException> { cutKey.copy(moduleId = "sequences\nbackup") }
        assertThrows<IllegalArgumentException> { pin.copy(sha256 = "unpinned") }
        assertThrows<IllegalArgumentException> { pin.copy(byteLength = -1) }
        assertThrows<IllegalArgumentException> { cut.entries.single().copy(entryId = "") }
        assertThrows<IllegalArgumentException> { cut.entries.single().copy(entryRevision = "old") }
        assertThrows<IllegalArgumentException> { cut.entries.single().copy(shotId = "") }
        assertThrows<IllegalArgumentException> { clip.copy(receiptId = "") }
        assertThrows<IllegalArgumentException> { clip.copy(digest = "unknown") }
        for (path in listOf("C:/arrival.yaml", "media\\arrival.yaml", "/arrival.yaml", "./arrival.yaml", "media/landing\n.png")) {
            assertThrows<IllegalArgumentException> { cut.document.copy(path = path) }
        }
    }

    @Test
    fun presentationOnlyWorkspaceCannotAttachToAnotherProjectSnapshot() {
        val installed = PresentationInstallationRef(session.presentationRevision, session.manifestDigest, true)
        val catalogueUri = workspace.root.resolve("src/main/storyboards/library.yaml")
        val presentation = PresentationWorkspaceSnapshot(workspace, catalogueUri, sha("library source"), installed, emptyList())
        val project = ProjectSnapshot(workspace, SourceDialect.JAVA, emptyList(), null, emptyList(), presentation = presentation)
        assertEquals(catalogueUri, project.presentation?.catalogue)
        val status = requireNotNull(project.presentation)
        assertEquals(sha("library source"), status.catalogueDigest)
        assertEquals(emptyList<Diagnostic>(), status.problems)
        val selected = requireNotNull(status.installation)
        assertEquals(session.manifestDigest, selected.manifestDigest)
        assertEquals(session.presentationRevision, selected.version)
        assertEquals(true, selected.available)
        val refreshed = workspace.copy(revision = 5)
        assertThrows<IllegalArgumentException> { project.copy(workspace = refreshed) }
        val lostTarget = Diagnostic("project.target-unavailable", "error", "The prepared target was removed", null, null, null)
        val prepared = PreparedProjectTarget(
            project.copy(workspace = refreshed, presentation = status.copy(workspace = refreshed)),
            Result.failure(listOf(lostTarget)),
        )
        val unavailable = prepared.target as Result.Failure
        assertEquals(listOf(lostTarget), unavailable.diagnostics)
        assertEquals(refreshed, prepared.project.presentation?.workspace)
        assertEquals(catalogueUri, prepared.project.presentation?.catalogue)
    }

    private fun sha(value: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()))
}
