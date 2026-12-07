package aurora.dreamiverse.sarga.ide.service.creative.artefacts

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOutput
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
    private val receipt =
        PresentationReceiptRef(
            StoryboardReceiptOwner.PRESENTATION,
            workspace.root,
            "arrival-animatic",
            "a".repeat(64),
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
        assertFailure(
            "artefact.storyboard-owner-unavailable",
            StoryboardReceiptQuery(workspace, sdk, target.copy(workspace = workspace)),
        )
    }

    @Test
    fun routesTheExactPresentationReceiptAndPreservesAnIssuerFailure() {
        val view = PresentationReceiptView(receipt, URI("http://127.0.0.1:8083/view/arrival"), "current")
        val stale =
            Result.failure(
                listOf(artefactDiagnostic("PRESENTATION_RECEIPT_STALE", "The output bytes changed.")),
            )
        val service =
            ArtefactService(
                presentationReceipts = { selected, ref ->
                    assertEquals(workspace, selected)
                    assertEquals(receipt.receiptId, ref.receiptId)
                    if (ref == receipt) Result.success(view) else stale
                },
                sdkReceipts = { _, _ -> error("Presentation receipt reached the SDK route") },
            )
        val request = StoryboardReceiptQuery(workspace, receipt)
        assertEquals(Result.success(StoryboardReceiptOutput.Presentation(view)), service.openStoryboardReceipt(request))
        assertEquals(stale, service.openStoryboardReceipt(request.copy(ref = receipt.copy(digest = "f".repeat(64)))))
    }

    @Test
    fun rejectsAReplacementPresentationReceiptEvenWhenTheOutputLocationMatches() {
        val previous = receipt.copy(receiptId = "previous-arrival")
        val service =
            ArtefactService(
                presentationReceipts = { _, _ ->
                    Result.success(
                        PresentationReceiptView(previous, URI("http://127.0.0.1:8083/view/arrival"), "current"),
                    )
                },
            )
        assertFailure("artefact.storyboard-receipt-mismatch", StoryboardReceiptQuery(workspace, receipt), service)
    }

    @Test
    fun preservesTheSdkReceiptOnlyWhenBothTheRecordedIdAndDigestAgree() {
        val target = TargetRef(workspace, ":course", "editor", "sarga", "graph", SourceDialect.KOTLIN)
        val native = receipt.copy(ownerKind = StoryboardReceiptOwner.SDK, receiptId = "arrival-map")
        val output =
            ArtefactRef(
                workspace.root.resolve("build/Arrival.umap"),
                "sarga.artifact.uri",
                native.digest,
                target,
                "unreal-editor",
                null,
                receiptId = native.receiptId,
            )
        val request = StoryboardReceiptQuery(workspace, native, target)
        val service =
            ArtefactService(sdkReceipts = { chosen, selected ->
                assertEquals(target, chosen)
                assertEquals(native, selected)
                Result.success(output)
            })
        assertEquals(
            Result.success(StoryboardReceiptOutput.Sdk(output.copy(storyboardReceipt = native))),
            service.openStoryboardReceipt(request),
        )
        for (different in listOf(output.copy(receiptId = "old-map"), output.copy(identity = "f".repeat(64)))) {
            assertFailure(
                "artefact.storyboard-receipt-mismatch",
                request,
                ArtefactService(sdkReceipts = { _, _ -> Result.success(different) }),
            )
        }
        val stale = Result.failure(listOf(artefactDiagnostic("artefact.modified", "The Unreal map changed.")))
        assertEquals(stale, ArtefactService(sdkReceipts = { _, _ -> stale }).openStoryboardReceipt(request))
    }

    private fun assertFailure(
        code: String,
        query: StoryboardReceiptQuery,
        owner: ArtefactService = service,
    ) {
        val result = assertInstanceOf(Result.Failure::class.java, owner.openStoryboardReceipt(query))
        assertEquals(code, result.diagnostics.single().code)
    }
}
