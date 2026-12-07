package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationCreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

/** Coordinates authored storyboard views and owner-scoped retained media for either editor. */
class PresentationCreativeClient(
    private val boards: PresentationStoryboardPort,
    private val media: MediaPort,
    private val artefacts: ArtefactPort,
) : PresentationCreativeClientApi {
    override fun boards(workspace: WorkspaceRef, cursor: String?) = boards.boards(workspace, cursor)
    override fun board(ref: PresentationBoardRef) = boards.open(ref)
    override fun shot(board: PresentationBoardRef, id: String) = boards.shot(board, id)
    override fun shotAt(board: PresentationBoardRef, time: Duration) = boards.shotAt(board, time)
    override fun timeline(query: PresentationTimelineQuery) = boards.timeline(query)

    override fun openView(board: PresentationBoardRef, id: String?, playback: Boolean) =
        ShotPreviewFlow.openView(board, id, playback, boards, media)

    override fun controlPlayback(request: PresentationPlaybackRequest) = boards.controlPlayback(request)
    override fun exportPlan(selection: PresentationExportSelection) = boards.exportPlan(selection)
    override fun export(review: PresentationExportReview) = boards.export(review)

    override fun openReceipt(query: StoryboardReceiptQuery): Result<StoryboardReceiptOutput> = when (query.ref.ownerKind) {
        StoryboardReceiptOwner.SDK -> artefacts.openStoryboardReceipt(query)
        StoryboardReceiptOwner.PRESENTATION -> when (val opened = media.presentationPreview(query.workspace, query.ref)) {
            is Result.Failure -> opened
            is Result.Success -> Result.success(StoryboardReceiptOutput.Presentation(opened.value))
        }
    }
}
