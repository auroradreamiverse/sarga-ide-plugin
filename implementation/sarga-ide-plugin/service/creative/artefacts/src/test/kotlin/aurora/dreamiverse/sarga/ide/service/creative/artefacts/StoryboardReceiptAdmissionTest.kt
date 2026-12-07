package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.net.URI

class StoryboardReceiptAdmissionTest {
    private val workspace = WorkspaceRef("course", URI.create("file:///workspaces/course/"), 4)
    private val service = ArtefactService()
    private val receipt = PresentationReceiptRef(
        StoryboardReceiptOwner.PRESENTATION, workspace.root, "arrival-animatic", "a".repeat(64),
    )

    @Test
    fun rejectsTheSameReceiptIdInAnotherWorkspaceBeforeProviderDiscovery() {
        val foreign = workspace.copy(root = URI.create("file:///workspaces/another-course/"))
        assertFailure("artefact.storyboard-receipt-workspace", StoryboardReceiptQuery(foreign, receipt))
    }

    @Test
    fun refusesToReopenPresentationOutputThroughAnSdkTarget() {
        val target = TargetRef(workspace, ":course", "editor", "sarga", "graph", SourceDialect.KOTLIN)
        assertFailure("artefact.storyboard-owner-unavailable", StoryboardReceiptQuery(workspace, receipt, target))
    }

    @Test
    fun requiresTheCurrentTargetForAnSdkReceipt() {
        val sdk = receipt.copy(ownerKind = StoryboardReceiptOwner.SDK)
        assertFailure("artefact.storyboard-receipt-target", StoryboardReceiptQuery(workspace, sdk))
        val stale = workspace.copy(revision = 3)
        val target = TargetRef(stale, ":course", "editor", "sarga", "graph", SourceDialect.KOTLIN)
        assertFailure("artefact.storyboard-receipt-target", StoryboardReceiptQuery(workspace, sdk, target))
    }

    private fun assertFailure(code: String, query: StoryboardReceiptQuery) {
        val result = assertInstanceOf(Result.Failure::class.java, service.openStoryboardReceipt(query))
        assertEquals(code, result.diagnostics.single().code)
    }
}
