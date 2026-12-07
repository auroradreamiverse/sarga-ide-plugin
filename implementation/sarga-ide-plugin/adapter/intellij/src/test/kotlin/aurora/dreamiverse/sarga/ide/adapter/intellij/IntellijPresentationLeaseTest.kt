package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI

class IntellijPresentationLeaseTest {
    private val workspace = WorkspaceRef("arrival", URI.create("file:///workspaces/arrival/"), 4)
    private val session = PresentationSessionRef(workspace, "1.2.0", "a".repeat(64), "qualified-arrival")
    private val board = PresentationBoardRef(session, "workshop/story/arrival/1.0", "b".repeat(64), "c".repeat(64), "d".repeat(64))
    private val lease = PresentationViewRef(URI.create("http://127.0.0.1:49162/presentation/playback/arrival"), board)

    @Test
    fun admitsTheRendererLeaseForTheCurrentWorkspace() {
        assertDoesNotThrow { validatePresentationLease(workspace, lease) }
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
            assertThrows<IllegalArgumentException> { validatePresentationLease(workspace, lease.copy(viewUri = URI.create(resource))) }
        }
    }
}
