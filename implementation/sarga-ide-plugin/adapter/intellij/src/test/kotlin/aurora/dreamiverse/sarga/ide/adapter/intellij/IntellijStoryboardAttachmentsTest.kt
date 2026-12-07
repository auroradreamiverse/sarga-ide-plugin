package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPreviewContent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class IntellijStoryboardAttachmentsTest {
    private val root = URI("file:///course/")
    private val target =
        TargetRef(WorkspaceRef("course", root, 6), ":", "boards", "pinned-sdk", "course-graph", SourceDialect.KOTLIN)
    private val boardSource = receipt("Arrival.sarga", "storyboard-source", null)
    private val animatic = receipt("arrival-animatic.json", "unreal.storyboard.media", "animatic")
    private val cutscene = receipt("arrival-cutscene.json", "unreal.storyboard.media", "cutscene")
    private val shot =
        StoryboardShot(
            "entrance",
            "Beacon entrance",
            0,
            null,
            null,
            emptyList(),
            emptyList(),
            listOf(animatic, cutscene),
            null,
        )
    private val board =
        StoryboardView(
            boardSource,
            "Arrival",
            "board-r6",
            listOf(shot),
            listOf(cutscene),
            sdkIdentity =
                StoryboardIdentity(
                    "arrival",
                    "typed",
                    "course",
                    "campaign",
                    "source",
                    boardSource.uri,
                    null,
                    null,
                    null,
                ),
        )

    @Test
    fun `whole board includes its own output and exact per-shot animatic and cutscene`() {
        val animaticPin = pin(animatic, shot.id, "animatic-preview")
        val cutscenePin = pin(cutscene, shot.id, "cutscene-preview")
        val boardPin = pin(cutscene, null, "whole-board-preview")
        val entrance = shot.copy(savedPreviews = listOf(animaticPin, cutscenePin, animaticPin))
        val current = board.copy(shots = listOf(entrance), savedPreviews = listOf(boardPin))

        val all = IntellijStoryboardPlayback.attachments(current, null)
        assertEquals(listOf(boardPin, animaticPin, cutscenePin), all.map { it.evidence })
        val selected = IntellijStoryboardPlayback.attachments(current, entrance)
        assertEquals(listOf(animatic, cutscene, animatic), selected.map { it.source })
        assertTrue(selected[0].label.contains("Beacon entrance"))
        assertTrue(selected[0].label.contains("animatic-preview"))
        assertTrue(selected[1].label.contains("cutscene-preview"))
    }

    @Test
    fun `outdated board and tampered digest URI receipt or format do not become playable`() {
        val exact = pin(animatic, shot.id, "animatic-preview")
        val staleOrTampered =
            listOf(
                exact.copy(availability = "stale"),
                exact.copy(boardRevision = "board-r5"),
                exact.copy(boardId = "departure"),
                exact.copy(shotId = "beacon"),
                exact.copy(content = exact.content.copy(receiptId = "cutscene")),
                exact.copy(content = exact.content.copy(digest = "another-digest")),
                exact.copy(content = exact.content.copy(uri = cutscene.uri)),
                exact.copy(content = exact.content.copy(format = "mp4")),
            )
        val compatible = exact.copy(content = exact.content.copy(format = null))
        val entrance = shot.copy(savedPreviews = staleOrTampered + compatible)

        val selected = IntellijStoryboardPlayback.attachments(board, entrance)
        assertEquals(compatible, selected.single().evidence)
        assertEquals(animatic, selected.single().source)
        assertTrue(IntellijStoryboardPlayback.attachments(board.copy(sdkIdentity = null), entrance).isEmpty())
    }

    @Test
    fun `frame lookup uses the saved profile and exact zero-based source ordinal`() {
        val request = MediaRequest(target, animatic, "beauty", null, null, null, null, profile = "unreal-sequence-png")
        val clock = checkNotNull(IntellijPlaybackClock.timeline(24, listOf(8L..14L)))
        val source = IntellijStoryboardFrameSource(request, clock, "main", 48L, 24L)
        val frame = source.frame(12)

        assertEquals(SavedMediaFrame("beauty", "unreal-sequence-png", 4, "main"), frame)
        assertEquals(4L, source.timelinePosition(52, 48, 24))
        assertNull(source.timelinePosition(52, 47, 24))
        assertNull(source.timelinePosition(52, 48, 25))
        assertEquals(source.frame(8), IntellijStoryboardFrameSource(request, clock, "main", null, null).frame(8))
    }

    private fun receipt(
        name: String,
        format: String,
        id: String?,
    ): ArtefactRef = ArtefactRef(root.resolve(name), format, "digest-$name", target, "storyboard", null, receiptId = id)

    private fun pin(
        ref: ArtefactRef,
        shotId: String?,
        profile: String,
    ): SavedStoryboardPreview =
        SavedStoryboardPreview(
            "arrival",
            board.revision,
            "entry-$profile",
            shotId,
            listOf(boardSource.uri),
            StoryboardPreviewContent(ref.uri, ref.identity, ref.receiptId, ref.format),
            "action-r2",
            profile,
            "profile-r3",
            mapOf("product" to "main"),
            "render-$profile",
            "current",
        )
}
