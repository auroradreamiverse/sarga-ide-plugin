package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI

class IntellijPresentationLeaseTest {
    private val workspace = WorkspaceRef("arrival", URI.create("file:///workspaces/arrival/"), 4)
    private val session = PresentationSessionRef(workspace, "1.2.0", "a".repeat(64), "qualified-arrival")
    private val board =
        PresentationBoardRef(session, "workshop/story/arrival/1.0", "b".repeat(64), "c".repeat(64), "d".repeat(64))
    private val lease = PresentationViewRef(URI.create("http://127.0.0.1:49162/presentation/playback/arrival"), board)

    @Test
    fun admitsTheRendererLeaseForTheCurrentWorkspace() {
        assertDoesNotThrow { validatePresentationLease(workspace, lease) }
    }

    @Test
    fun acceptsTheCurrentPlaybackAndRejectsPlaybackIssuedForADifferentBoard() {
        val playback =
            PresentationPlaybackSnapshot(
                PresentationPlaybackRef(board, "e".repeat(64), "arrival-preview"),
                "playing-r1",
                PresentationPlaybackState.PLAYING,
                StoryboardClock(24, 0),
                StoryboardTickRange(0, 24),
                8,
                null,
                0,
                emptyList(),
            )
        val current = lease.copy(playback = playback)
        assertDoesNotThrow { validatePresentationLease(workspace, current) }

        // Exercise the same deserialization boundary as the LSP adapter. A typed lease cannot carry this mismatch.
        val payload = wireJson.toJsonTree(current).asJsonObject
        payload
            .getAsJsonObject("playback")
            .getAsJsonObject("ref")
            .add("board", wireJson.toJsonTree(board.copy(boardId = "workshop/story/departure/1.0")))
        val foreign = wireJson.fromJson(payload, PresentationViewRef::class.java)
        val diagnostic = assertThrows<IllegalArgumentException> { validatePresentationLease(workspace, foreign) }
        assertEquals("The playback lease belongs to another board.", diagnostic.message)
    }

    @Test
    fun rejectsATabLeaseAfterItsWorkspaceRevisionChanges() {
        val stale = workspace.copy(revision = 5)
        val diagnostic = assertThrows<IllegalArgumentException> { validatePresentationLease(stale, lease) }
        assertEquals("The Presentation view belongs to another workspace revision.", diagnostic.message)
    }

    @Test
    fun rejectsAViewWithCredentialsOrANonLoopbackHostBeforeCreatingTheBrowser() {
        for (resource in listOf(
            "http://127.0.0.1@outside.example:49162/presentation/playback/arrival",
            "http://outside.example:49162/presentation/playback/arrival",
            "file:///workspace/build/presentation/animatics/arrival.mp4",
        )) {
            assertThrows<IllegalArgumentException> {
                validatePresentationLease(workspace, lease.copy(viewUri = URI.create(resource)))
            }
        }
    }
}
