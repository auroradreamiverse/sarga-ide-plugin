package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.net.URI

class PresentationMediaRoutingTest {
    private val workspace = WorkspaceRef("arrival", URI.create("file:///workspaces/arrival/"), 1)
    private val digest = "a".repeat(64)
    private val export = PresentationReceiptRef(StoryboardReceiptOwner.PRESENTATION, workspace.root, "arrival-export", digest)
    private val service = MediaService()

    @Test
    fun authoredMediaRequiresAnExplicitPresentationSelection() {
        val session = PresentationSessionRef(workspace, "1.2.0", "b".repeat(64), "current")
        val board = PresentationBoardRef(session, "workshop/story/arrival/1.0", "c".repeat(64), digest, "d".repeat(64))
        val result = service.presentationView(PresentationViewSelection(board))
        assertEquals("media.presentation-unavailable", assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code)
    }

    @Test
    fun rejectsAnSdkReceiptOrAReceiptFromAnotherWorkspaceOnThePresentationRoute() {
        val native = service.presentationPreview(workspace, export.copy(ownerKind = StoryboardReceiptOwner.SDK))
        val other = service.presentationPreview(workspace.copy(root = URI.create("file:///workspaces/other/")), export)
        for (result in listOf(native, other)) {
            assertEquals("media.selection", assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code)
        }
    }

    @Test
    fun anExportCannotBecomeNativeMediaByAttachingAnSdkTarget() {
        val target = TargetRef(workspace, ":", "editor", "sarga", "graph", SourceDialect.KOTLIN)
        val ref = ArtefactRef(
            URI.create("file:///workspaces/arrival/build/presentation/animatics/arrival.mp4"),
            "mp4", digest, target, null, null, receiptId = export.receiptId, storyboardReceipt = export,
        )
        assertFalse(validMediaRef(ref))
    }
}
