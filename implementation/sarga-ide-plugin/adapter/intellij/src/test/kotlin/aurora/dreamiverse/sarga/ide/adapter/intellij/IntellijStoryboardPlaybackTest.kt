package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.ImageIcon
import javax.swing.JSlider
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijStoryboardPlaybackTest : IntellijSdkPlatformTestCase() {
    fun testSavedArrivalAnimaticAndCutsceneEachPlayTheirOwnVerifiedFrame() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (snapshot, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val input =
            IntellijActionSubject(
                evidence = IntellijEvidenceSelection(storyboard = StoryboardActionQuery(board.board, shot.id)),
            )
        val context = interact { requests.actionContext(IntellijActionSelection(input, snapshot.workspace)) }
        val choice =
            context.actions
                .single { it.id == "storyboard.saved-media" }
                .candidates
                .single()
        val anchor = IntellijActionAnchor(null, null, snapshot.workspace)
        val results =
            listOf("04-media.frames.open.jsonl", "06-media.frames.open.jsonl").map {
                wire(evidence.resolve(it)).getAsJsonObject("result")
            }
        val attachments = IntellijStoryboardPlayback.attachments(board, shot)
        val identities =
            withWindow { window ->
                results.map { frame ->
                    val receipt = frame.getAsJsonObject("bundle").get("receiptId").asString
                    val selected = attachments.single { it.source.receiptId == receipt }
                    assertEquals(shot.id, selected.evidence.shotId)
                    assertEquals(board.revision, selected.evidence.boardRevision)
                    select("Saved Storyboard Media") { labels -> labels.single { receipt in it } }
                    interact {
                        SargaWorkflowAction.dispatchContextual(
                            project,
                            anchor,
                            "storyboard.saved-media",
                            context.scope,
                            choice,
                        )
                    }
                    val icon =
                        interact(15_000) {
                            withTimeout(12_000) {
                                var current = playerLabel(window, "Saved storyboard frame").icon as? ImageIcon
                                while (current == null) {
                                    delay(25)
                                    current = playerLabel(window, "Saved storyboard frame").icon as? ImageIcon
                                }
                                current
                            }
                        }
                    val expected = frame.getAsJsonObject("content")
                    val png = Path.of(icon.description)
                    assertEquals(Path.of(URI(expected.get("uri").asString)), png)
                    val digest = storyboardFileDigest(png)
                    assertEquals(expected.get("digest").asString, digest)
                    assertTrue(
                        playerLabelOnEdt(window, "Timecode").contains("frames ${frame.get("sourceFrame").asLong}"),
                    )
                    digest
                }
            }
        assertEquals(2, identities.distinct().size)
    }

    fun testSelectedShotResultsPreserveTheAnimaticAndCutsceneReceipts() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val storyboards = project.service<IntellijStoryboards>()
        val expected = arrivalReceiptIds(evidence)
        withWindow { window ->
            interact { storyboards.open(board.board, shot.id, board.revision) }
            val selected = selectedStoryboard(window)
            assertTrue(selected.label.contains(shot.id))
            interact { selected.actions.getValue("View Results")() }
            assertEquals("Storyboard Results", window.contentManager.selectedContent?.displayName)
            assertEquals(expected, resultRefs(window).mapNotNull { it.receiptId }.toSet())
            val summary = notes(window)
            assertTrue(summary.contains("Entry · ${shot.id}"))
            assertTrue(summary.contains("Revision · ${board.revision}"))
        }
    }

    fun testWholeBoardResultsFollowTheSavedShotReceiptPointers() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val storyboards = project.service<IntellijStoryboards>()
        val expected = arrivalReceiptIds(evidence)
        withWindow { window ->
            interact { storyboards.open(board.board, expectedRevision = board.revision) }
            val whole = selectedStoryboard(window)
            assertEquals(board.title, whole.label)
            interact { whole.actions.getValue("View Results")() }
            val actual = resultRefs(window).mapNotNull { it.receiptId }.toSet()
            assertTrue(actual.containsAll(expected))
            assertTrue(notes(window).contains("Entry · Whole board"))
        }
    }

    fun testLinkedCutsceneOpensOnlyItsExactSavedReceipt() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val cutsceneId =
            wire(evidence.resolve("06-media.frames.open.jsonl"))
                .getAsJsonObject("result")
                .getAsJsonObject("bundle")
                .get("receiptId")
                .asString
        val cutscene = shot.media.single { it.receiptId == cutsceneId }
        val storyboards = project.service<IntellijStoryboards>()
        withWindow { window ->
            interact { storyboards.open(board.board, shot.id, board.revision) }
            val media = selectedStoryboard(window).children.single { it.details.contains(cutscene.identity) }
            interact { media.actions.getValue("Open Linked Media")() }
            assertEquals("Storyboard Linked Result", window.contentManager.selectedContent?.displayName)
            assertEquals(listOf(cutscene), resultRefs(window))
            assertTrue(notes(window).contains(board.title))
            assertTrue(notes(window).contains(shot.id))
        }
    }

    fun testOpeningAStaleRevisionOrMissingShotKeepsTheCurrentBoard() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val storyboards = project.service<IntellijStoryboards>()
        withWindow { window ->
            interact { storyboards.open(board.board, shot.id, board.revision) }
            val before = window.contentManager.selectedContent
            val stale = interact { runCatching { storyboards.open(board.board, shot.id, "prior-board-revision") } }
            assertEquals("The selected board revision changed.", stale.exceptionOrNull()?.message)
            val missing = interact { runCatching { storyboards.open(board.board, "removed-shot", board.revision) } }
            assertEquals("The selected shot is no longer in this board.", missing.exceptionOrNull()?.message)
            assertSame(before, window.contentManager.selectedContent)
        }
    }

    fun testPlaybackClockKeepsAnUnavailableFrameBetweenPublishedRanges() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val item =
            wire(evidence.resolve("03-media.query.jsonl"))
                .getAsJsonObject("result")
                .getAsJsonArray("items")
                .single()
                .asJsonObject
        val rate = decode<MediaTimebase>(item.get("timebase"))
        val first = decode<MediaRange>(item.getAsJsonArray("availableRanges").single())
        val afterGap = MediaRange("frames", first.endExclusive + 1, first.endExclusive + 2)
        val clock = checkNotNull(IntellijPlaybackClock.create(rate, listOf(first, afterGap)))
        assertTrue(clock.available(first.start))
        assertEquals(listOf(first.endExclusive..first.endExclusive), clock.gaps)
        assertFalse(clock.available(first.endExclusive))
        assertEquals(afterGap.start, clock.atSeconds(2 * clock.secondsPerUnit))
        assertEquals("00:00:00.041", clock.timecode(first.endExclusive))
    }

    fun testWholeBoardMediaPickerListsTheTwoExactSavedSequencesAndAllowsCancellation() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val expected = arrivalReceiptIds(evidence)
        val storyboards = project.service<IntellijStoryboards>()
        withWindow { window ->
            interact { storyboards.open(board.board, expectedRevision = board.revision) }
            val before = window.contentManager.selectedContent
            val whole = selectedStoryboard(window)
            select("Saved Storyboard Media", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(expected, expected.filter { id -> labels.count { id in it } == 1 }.toSet())
                labels.single { expected.first() in it }
            }
            interact { whole.actions.getValue("Preview Saved Media")() }
            assertSame(before, window.contentManager.selectedContent)
        }
    }

    fun testStaleFrameDigestDoesNotPlayAnUnrelatedReceiptForTheSameShot() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val attached = IntellijStoryboardPlayback.attachments(board, shot).first()
        val previous = attached.source.copy(identity = "superseded-saved-frame-digest")
        val stalePin = attached.evidence.copy(content = attached.evidence.content.copy(digest = previous.identity))
        val staleShot = shot.copy(media = listOf(previous), savedPreviews = listOf(stalePin))
        val altered = board.copy(shots = listOf(staleShot))

        withWindow { window ->
            val playback = IntellijStoryboardPlayback(requests, project.service())
            interact { playback.open(altered, staleShot, chooseMedia = true) }
            val content = checkNotNull(window.contentManager.selectedContent)
            assertEquals(shot.title, content.displayName)
            assertNull(UIUtil.findComponentOfType(content.component, JSlider::class.java))
            assertTrue(notes(window).contains(checkNotNull(previous.receiptId)))
            assertTrue(notes(window).contains("Shot · ${shot.id}"))
        }
    }

    fun testAFrameRequestOutsideTheSavedRangeNeverOpensAnotherMember() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val attachment = IntellijStoryboardPlayback.attachments(board, shot).first()
        val published = wire(evidence.resolve("03-media.query.jsonl")).getAsJsonObject("result")
        val item = published.getAsJsonArray("items").single().asJsonObject
        val timebase = decode<MediaTimebase>(item.get("timebase"))
        val range = decode<MediaRange>(item.getAsJsonArray("availableRanges").single())
        val clock = checkNotNull(IntellijPlaybackClock.create(timebase, listOf(range)))
        val request =
            MediaRequest(
                checkNotNull(attachment.source.target ?: board.board.target),
                attachment.source,
                "beauty",
                null,
                null,
                null,
                null,
                profile = attachment.evidence.profileId,
            )
        val track = IntellijStoryboardFrameSource(request, clock, null, null, null)
        val media = IntellijMediaViews(requests, project.service())
        for (frame in listOf(range.start - 1, range.endExclusive)) {
            val failure = interact { runCatching { media.savedStoryboardFrame(track, frame) }.exceptionOrNull() }
            assertEquals("Frame $frame is outside the saved intervals.", failure?.message)
        }
    }

    fun testLinkedAnimaticKeepsTheVerifiedSourceInsteadOfSelectingTheCutscene() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val frame = wire(evidence.resolve("04-media.frames.open.jsonl")).getAsJsonObject("result")
        val animaticId = frame.getAsJsonObject("bundle").get("receiptId").asString
        val selected = shot.media.single { it.receiptId == animaticId }
        val storyboards = project.service<IntellijStoryboards>()
        withWindow { window ->
            interact { storyboards.open(board.board, shot.id, board.revision) }
            val media = selectedStoryboard(window).children.single { it.details.contains(selected.identity) }
            interact { media.actions.getValue("Open Linked Media")() }
            assertEquals(listOf(selected), resultRefs(window))
            assertEquals("Storyboard Linked Result", window.contentManager.selectedContent?.displayName)
            assertTrue(notes(window).contains(shot.id))
        }
    }

    fun testDirectSavedUnrealFrameReopensEachBundleMemberAtItsPublishedPosition() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val attachments = IntellijStoryboardPlayback.attachments(board, shot).associateBy { it.source.receiptId }
        val media = IntellijMediaViews(requests, project.service())
        for (file in listOf("04-media.frames.open.jsonl", "06-media.frames.open.jsonl")) {
            val result = wire(evidence.resolve(file)).getAsJsonObject("result")
            val id = result.getAsJsonObject("bundle").get("receiptId").asString
            val attachment = attachments.getValue(id)
            val track = savedFrameTrack(board, attachment)
            assertEquals(8L, track.clock.start)
            val frame = interact { media.savedStoryboardFrame(track, 8) }
            val path = Path.of(checkNotNull(frame.image).description)
            assertTrue(path.startsWith(Path.of(attachment.source.uri)))
            assertTrue(path.fileName.toString().endsWith(".png"))
            assertTrue(frame.status.startsWith("Frame 8 · "))
            assertEquals(frame.status.substringAfter(" · "), storyboardFileDigest(path))
        }
    }

    fun testUnrealFrameOutsideItsBundleCannotFallBackToABlenderOrdinal() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val media = IntellijMediaViews(requests, project.service())
        for (attachment in IntellijStoryboardPlayback.attachments(board, shot)) {
            val track = savedFrameTrack(board, attachment)
            for (position in listOf(0L, 7L, 9L, Long.MAX_VALUE)) {
                val failure = interact { runCatching { media.savedStoryboardFrame(track, position) }.exceptionOrNull() }
                assertEquals("Frame $position is outside the saved intervals.", failure?.message)
            }
        }
    }

    fun testShotAttachmentsRequireTheFullReceiptPinEvenWhenBothMediaOutputsShareTheShot() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val attachments = IntellijStoryboardPlayback.attachments(board, shot)
        assertEquals(2, attachments.size)
        val original = attachments.first()
        val alternative = attachments.last()
        val pin = original.evidence.content
        for (changed in listOf(
            pin.copy(receiptId = alternative.source.receiptId),
            pin.copy(digest = alternative.source.identity),
            pin.copy(uri = alternative.source.uri),
            pin.copy(format = "sarga.blender.rendered-frame-files"),
        )) {
            val candidate =
                shot.copy(savedPreviews = listOf(original.evidence.copy(content = changed), alternative.evidence))
            assertEquals(listOf(alternative), IntellijStoryboardPlayback.attachments(board, candidate))
        }
    }

    fun testPreviousBoardOrForeignShotPreviewIsKeptOutOfThePlaybackPicker() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val attachments = IntellijStoryboardPlayback.attachments(board, shot)
        assertEquals(2, attachments.size)
        val pinned = attachments.first().evidence
        for (replaced in listOf(
            pinned.copy(availability = "stale"),
            pinned.copy(boardRevision = "previous-arrival-board"),
            pinned.copy(shotId = "another-shot"),
            pinned.copy(boardId = "another-arrival-board"),
        )) {
            val selection = shot.copy(savedPreviews = listOf(replaced, attachments.last().evidence))
            assertEquals(listOf(attachments.last()), IntellijStoryboardPlayback.attachments(board, selection))
        }
    }

    fun testLegacyPreviewWithoutAFormatStillRequiresReceiptDigestAndUriEquality() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val known = IntellijStoryboardPlayback.attachments(board, shot).first()
        val legacy = known.evidence.copy(content = known.evidence.content.copy(format = null))
        val selected = shot.copy(savedPreviews = listOf(legacy))
        assertEquals(listOf(known.source), IntellijStoryboardPlayback.attachments(board, selected).map { it.source })
        val changed = known.source.copy(identity = "superseded-digest")
        assertEmpty(IntellijStoryboardPlayback.attachments(board, selected.copy(media = listOf(changed))))
    }

    fun testAChangedSavedAttachmentProfileShowsAnUnavailablePreviewWithoutSwappingBundles() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val original = IntellijStoryboardPlayback.attachments(board, shot).first()
        val changed = original.evidence.copy(profileId = "another-unreal-profile")
        val selected = shot.copy(media = listOf(original.source), savedPreviews = listOf(changed))
        val owner = checkNotNull(original.source.target ?: board.board.target)
        val query = MediaRequest(owner, original.source, null, null, null, null, null)
        val saved = interact { IntellijMediaViews(requests, project.service()).savedStoryboardMedia(query) }
        assertFalse(saved.profile == changed.profileId)
        val expected =
            saved.diagnostics.firstOrNull()?.description() ?: "The saved preview has no verified frame interval."
        withWindow { window ->
            interact {
                IntellijStoryboardPlayback(
                    requests,
                    project.service(),
                ).open(board.copy(shots = listOf(selected)), selected, chooseMedia = true)
            }
            val current = checkNotNull(window.contentManager.selectedContent)
            assertEquals(shot.title, current.displayName)
            assertNull(UIUtil.findComponentOfType(current.component, JSlider::class.java))
            assertTrue(notes(window), notes(window).contains(expected))
            assertTrue(notes(window).contains(checkNotNull(original.source.receiptId)))
        }
    }

    fun testEmptySavedPreviewSelectionExplainsItWithoutOpeningTheOtherShotsMedia() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val unpublished = shot.copy(media = emptyList(), savedPreviews = emptyList())
        withWindow { window ->
            interact {
                IntellijStoryboardPlayback(
                    requests,
                    project.service(),
                ).open(board, unpublished, chooseMedia = true)
            }
            val current = checkNotNull(window.contentManager.selectedContent)
            assertEquals(shot.title, current.displayName)
            assertTrue(notes(window).contains("No current playable media was published for this selection."))
            assertTrue(arrivalReceiptIds(evidence).none { it in notes(window) })
            assertNull(UIUtil.findComponentOfType(current.component, JSlider::class.java))
        }
    }

    fun testWholeBoardMergesDuplicatePreviewRecordsIntoOneChoicePerReceipt() {
        val evidence = environmentPath("SARGA_INTELLIJ_PLAYBACK_EVIDENCE")
        val (_, board) = savedArrival(evidence)
        val shot = board.shots.single { it.id == "arrival" }
        val records = shot.savedPreviews.orEmpty()
        val repeated = shot.copy(savedPreviews = records + records)
        assertEquals(
            arrivalReceiptIds(evidence),
            IntellijStoryboardPlayback
                .attachments(
                    board.copy(shots = listOf(repeated)),
                    null,
                ).map { it.source.receiptId }
                .toSet(),
        )
        assertEquals(2, IntellijStoryboardPlayback.attachments(board.copy(shots = listOf(repeated)), null).size)
    }

    private fun savedFrameTrack(
        board: StoryboardView,
        attachment: IntellijStoryboardAttachment,
    ): IntellijStoryboardFrameSource {
        val ref = attachment.source
        val owner = checkNotNull(ref.target ?: board.board.target)
        val base = MediaRequest(owner, ref, null, null, null, null, null)
        val view = interact { IntellijMediaViews(requests, project.service()).savedStoryboardMedia(base) }
        val clock = checkNotNull(IntellijPlaybackClock.create(checkNotNull(view.timebase), view.availableRanges))
        return IntellijStoryboardFrameSource(
            base.copy(variant = checkNotNull(view.metadata["pass"]), profile = checkNotNull(view.profile)),
            clock,
            view.settings["productId"],
            view.settings["sequenceClockOrigin"]?.toLongOrNull(),
            view.settings["sequenceClockRate"]?.toLongOrNull(),
        )
    }

    private suspend fun playerLabel(
        window: ToolWindow,
        label: String,
    ): JBLabel =
        withContext(Dispatchers.EDT) {
            val component = checkNotNull(window.contentManager.selectedContent).component
            labels(component).single { it.accessibleContext.accessibleName == label }
        }

    private fun playerLabelOnEdt(
        window: ToolWindow,
        label: String,
    ): String = interact { withContext(Dispatchers.EDT) { playerLabel(window, label).text } }

    private fun labels(component: Component): Sequence<JBLabel> =
        sequence {
            if (component is JBLabel) yield(component)
            if (component is Container) for (child in component.components) yieldAll(labels(child))
        }

    private fun <T> withWindow(use: (ToolWindow) -> T): T {
        val windows = ToolWindowManager.getInstance(project)
        val previous = windows.getToolWindow("Sarga")
        val window = previous ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            return use(window)
        } finally {
            if (previous == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun wire(path: Path): JsonObject = JsonParser.parseString(Files.readString(path)).asJsonObject

    private fun savedArrival(evidence: Path): Pair<ProjectSnapshot, StoryboardView> {
        val workspace = URI(wire(evidence.resolve("sdk-host.jsonl")).get("workspaceUri").asString)
        val snapshot = interact { requests.read { it.openProject(OpenProject(workspace)) } }
        val catalogue = interact { requests.projectStoryboards(IntellijProjectViewQuery(snapshot.workspace)) }
        val ref = catalogue.items.single { it.title == "Arrival" }.board
        return snapshot to interact { requests.query<StoryboardView>(ref, SargaWorkflowServer::storyboard) }
    }

    private fun arrivalReceiptIds(evidence: Path): Set<String> =
        listOf("04-media.frames.open.jsonl", "06-media.frames.open.jsonl")
            .map {
                wire(evidence.resolve(it))
                    .getAsJsonObject("result")
                    .getAsJsonObject("bundle")
                    .get("receiptId")
                    .asString
            }.toSet()

    private fun tree(window: ToolWindow): Tree =
        checkNotNull(
            UIUtil.findComponentOfType(checkNotNull(window.contentManager.selectedContent).component, Tree::class.java),
        )

    private fun selectedStoryboard(window: ToolWindow): IntellijStoryboardItem =
        (tree(window).lastSelectedPathComponent as DefaultMutableTreeNode).userObject as IntellijStoryboardItem

    private fun resultRefs(window: ToolWindow): List<ArtefactRef> =
        (tree(window).model.root as DefaultMutableTreeNode).depthFirstEnumeration().toList().mapNotNull {
            ((it as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref
        }

    private fun notes(window: ToolWindow): String =
        checkNotNull(
            UIUtil.findComponentOfType(
                checkNotNull(window.contentManager.selectedContent).component,
                JBTextArea::class.java,
            ),
        ).text
}
