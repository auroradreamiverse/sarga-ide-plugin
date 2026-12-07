package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Duration

class PresentationMediaRoutingTest {
    private val workspace = WorkspaceRef("arrival", URI.create("file:///workspaces/arrival/"), 1)
    private val digest = "a".repeat(64)
    private val export =
        PresentationReceiptRef(StoryboardReceiptOwner.PRESENTATION, workspace.root, "arrival-export", digest)
    private val service = MediaService()

    @Test
    fun authoredMediaRequiresAnExplicitPresentationSelection() {
        val session = PresentationSessionRef(workspace, "1.2.0", "b".repeat(64), "current")
        val board = PresentationBoardRef(session, "workshop/story/arrival/1.0", "c".repeat(64), digest, "d".repeat(64))
        val result = service.presentationView(PresentationViewSelection(board))
        assertEquals(
            "media.presentation-unavailable",
            assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code,
        )
    }

    @Test
    fun rejectsAnSdkReceiptOrAReceiptFromAnotherWorkspaceOnThePresentationRoute() {
        val native = service.presentationPreview(workspace, export.copy(ownerKind = StoryboardReceiptOwner.SDK))
        val other = service.presentationPreview(workspace.copy(root = URI.create("file:///workspaces/other/")), export)
        for (result in listOf(native, other)) {
            assertEquals(
                "media.selection",
                assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code,
            )
        }
        assertEquals(
            "media.presentation-unavailable",
            assertInstanceOf(
                Result.Failure::class.java,
                service.presentationPreview(workspace, export),
            ).diagnostics.single().code,
        )
    }

    @Test
    fun anExportCannotBecomeNativeMediaByAttachingAnSdkTarget() {
        val target = TargetRef(workspace, ":", "editor", "sarga", "graph", SourceDialect.KOTLIN)
        val ref =
            ArtefactRef(
                URI.create("file:///workspaces/arrival/build/presentation/animatics/arrival.mp4"),
                "mp4",
                digest,
                target,
                null,
                null,
                receiptId = export.receiptId,
                storyboardReceipt = export,
            )
        assertFalse(validMediaRef(ref))
    }

    @Test
    fun authoredMediaKeepsTheExactBoardSelectionAndIssuingView() {
        val session = PresentationSessionRef(workspace, "1.2.0", "b".repeat(64), "current")
        val board = PresentationBoardRef(session, "workshop/story/arrival/1.0", "c".repeat(64), digest, "d".repeat(64))
        val view = PresentationViewRef(URI("http://127.0.0.1:14328/view/arrival"), board)
        val request = PresentationViewSelection(board)
        val route =
            object : PresentationStoryboardPort {
                override fun openView(selection: PresentationViewSelection): Result<PresentationViewRef> {
                    assertEquals(request, selection)
                    return Result.success(view)
                }

                override fun boards(
                    workspace: WorkspaceRef,
                    cursor: String?,
                ) = error("Unexpected catalogue request")

                override fun open(board: PresentationBoardRef) = error("Unexpected board request")

                override fun shot(
                    board: PresentationBoardRef,
                    id: String,
                ) = error("Unexpected entry request")

                override fun shotAt(
                    board: PresentationBoardRef,
                    time: Duration,
                ) = error("Unexpected timed entry request")

                override fun timeline(query: PresentationTimelineQuery) = error("Unexpected timeline request")

                override fun controlPlayback(request: PresentationPlaybackRequest) =
                    error("Unexpected playback request")

                override fun exportPlan(selection: PresentationExportSelection) = error("Unexpected export plan")

                override fun export(review: PresentationExportReview) = error("Unexpected export")
            }
        assertEquals(Result.success(view), MediaService(presentation = route).presentationView(request))
    }

    @Test
    fun forwardsFreshOrStaleExportViewsAndRejectsAnSdkResultFromThePresentationRoute() {
        val qualified = PresentationReceiptView(export, URI("http://127.0.0.1:14328/output/arrival"), "current")
        val stale = mediaFailure("PRESENTATION_RECEIPT_STALE", "The export bytes changed.")
        val native = ArtefactRef(workspace.root.resolve("build/native.mp4"), "mp4", digest, null, null, null)
        val provider =
            object : ArtefactPort {
                var response: Result<StoryboardReceiptOutput> =
                    Result.success(
                        StoryboardReceiptOutput.Presentation(qualified),
                    )

                override fun openStoryboardReceipt(query: StoryboardReceiptQuery): Result<StoryboardReceiptOutput> {
                    assertEquals(StoryboardReceiptQuery(workspace, export), query)
                    return response
                }

                override fun browse(query: ArtefactQuery) = error("Unexpected SDK browse")

                override fun open(ref: ArtefactRef) = error("Unexpected SDK open")

                override fun project(query: ArtefactProjectionQuery) = error("Unexpected SDK projection")
            }
        val media = MediaService(artefacts = provider)
        assertEquals(Result.success(qualified), media.presentationPreview(workspace, export))
        provider.response = stale
        assertEquals(stale, media.presentationPreview(workspace, export))
        provider.response = Result.success(StoryboardReceiptOutput.Sdk(native))
        val wrongIssuer = assertInstanceOf(Result.Failure::class.java, media.presentationPreview(workspace, export))
        assertEquals("media.selection", wrongIssuer.diagnostics.single().code)
    }
}
