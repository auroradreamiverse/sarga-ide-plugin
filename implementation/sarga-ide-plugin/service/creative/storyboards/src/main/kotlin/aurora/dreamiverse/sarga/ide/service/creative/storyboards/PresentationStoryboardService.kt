package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimeline
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.util.stream.Stream

/** Uses the workspace provider for authoring data, timing, media grants and animatic exports. */
internal class PresentationStoryboardService(
    private val provider: PresentationStoryboardAccess,
    private val selector: ShotSelection,
) : PresentationStoryboardPort {
    override fun boards(workspace: WorkspaceRef, cursor: String?): Result<Page<StoryboardView>> =
        provider.boards(workspace, cursor).checked { page ->
            page.revision.isNotBlank() && page.items.all { view ->
                val board = view.presentationBoard
                board?.session?.workspace == workspace && board.catalogueRevision == page.revision && view.board.target == null
            }
        }

    override fun open(board: PresentationBoardRef): Result<StoryboardView> = provider.open(board).checked { view ->
        val pinned = view.presentationBoard ?: return@checked false
        matchesBoard(board, pinned) && pinned.boardRevision != null && view.revision == pinned.boardRevision
    }

    override fun shot(board: PresentationBoardRef, id: String): Result<StoryboardShot> {
        if (id.isBlank()) return storyboardFailure("storyboard.shot", "Choose an entry in the selected storyboard revision.")
        val current = if (board.boardRevision == null) when (val view = open(board)) {
            is Result.Failure -> return view
            is Result.Success -> checkNotNull(view.value.presentationBoard)
        } else board
        val pinned = current.copy(entryId = id, entryRevision = current.entryRevision.takeIf { current.entryId == id })
        return when (val view = open(pinned)) {
            is Result.Failure -> view
            is Result.Success -> selector.select(view.value, id)
        }
    }

    override fun shotAt(board: PresentationBoardRef, time: Duration): Result<StoryboardShot> {
        if (time.isNegative) return storyboardFailure("storyboard.time", "Choose a non-negative timeline position.")
        val view = when (val opened = open(board)) {
            is Result.Failure -> return opened
            is Result.Success -> opened.value
        }
        val selection = view.presentationTiming
            ?: return storyboardFailure("storyboard.timeline-unavailable", "This storyboard revision has no resolved timeline.")
        val entries = mutableListOf<PresentationTimelineItem.Entry>()
        var first: PresentationTimeline? = null
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        do {
            val current = when (val response = timeline(PresentationTimelineQuery(selection, cursor = cursor))) {
                is Result.Failure -> return response
                is Result.Success -> response.value
            }
            if (first == null) first = current
            if (current.timelineDigest != first.timelineDigest || current.items.revision != first.items.revision ||
                current.clock != first.clock || current.range != first.range) return wrongSelection()
            entries.addAll(current.items.items.filterIsInstance<PresentationTimelineItem.Entry>())
            cursor = current.items.next
            if (cursor != null && !seen.add(cursor)) return wrongSelection()
        } while (cursor != null)
        val tick = selector.tick(checkNotNull(first).clock, time)
            ?: return storyboardFailure("storyboard.time", "The chosen position exceeds the resolved clock.")
        return selector.atTick(view, entries, tick)
    }

    override fun timeline(query: PresentationTimelineQuery): Result<PresentationTimeline> =
        provider.resolveTimeline(query).checked { it.selection == query.selection && it.window == query.window }

    override fun openView(selection: PresentationViewSelection): Result<PresentationViewRef> =
        provider.openView(selection).checked {
            matchesBoard(selection.board, it.board) && it.playback?.ref?.timelineDigest == selection.timelineDigest
        }

    override fun controlPlayback(request: PresentationPlaybackRequest): Result<PresentationPlaybackSnapshot> =
        provider.controlPlayback(request).checked { it.ref == request.ref }

    override fun exportPlan(selection: PresentationExportSelection): Result<PresentationExportPlan> =
        provider.exportPlan(selection).checked { it.selection == selection && it.destination == selection.destination }

    override fun export(review: PresentationExportReview): Operation<PresentationReceiptRef> {
        val grant = review.grant
        if (!grant.trusted || grant.action != "export-animatic" || grant.confirmation.isBlank() ||
            grant.selectionFingerprint != review.plan.planRevision) {
            return StoryboardRunOperation.rejected(storyboardFailure("storyboard.unapproved", "Approve the exact animatic export."))
        }
        val workspace = review.plan.selection.timing.board.session.workspace
        return presentationExportOperation(provider.export(review), workspace)
    }

    private fun <T> Result<T>.checked(matches: (T) -> Boolean): Result<T> = when (this) {
        is Result.Failure -> this
        is Result.Success -> if (matches(value)) this else wrongSelection()
    }

    private fun wrongSelection() =
        storyboardFailure("storyboard.presentation-scope", "Presentation returned a different board, timeline or view.")

    private fun matchesBoard(expected: PresentationBoardRef, actual: PresentationBoardRef): Boolean =
        actual.session == expected.session && actual.boardId == expected.boardId && actual.catalogueRevision == expected.catalogueRevision &&
            (expected.boardRevision == null || expected.boardRevision == actual.boardRevision && expected.sourceDigest == actual.sourceDigest) &&
            expected.entryId == actual.entryId && (expected.entryRevision == null || expected.entryRevision == actual.entryRevision)
}

private fun presentationExportOperation(
    native: Operation<PresentationReceiptRef>,
    workspace: WorkspaceRef,
): Operation<PresentationReceiptRef> = object : Operation<PresentationReceiptRef> by native {
    override fun events(): Stream<OperationEvent<PresentationReceiptRef>> {
        var sequence = -1L
        var wrong = false
        return native.events().map { event ->
            val receipt = (event.terminal as? Result.Success)?.value
            wrong = wrong || event.operationId != id || event.sequence <= sequence ||
                receipt != null && (receipt.ownerKind != StoryboardReceiptOwner.PRESENTATION || receipt.workspace != workspace.root)
            sequence = event.sequence
            if (wrong) {
                val failure = storyboardFailure("storyboard.export-output", "The animatic receipt does not match the reviewed workspace.")
                event.copy(
                    operationId = id,
                    phase = OperationPhase.FAILED,
                    outputs = emptyList(),
                    snapshot = null,
                    terminal = failure.takeIf { event.terminal != null },
                    diagnostics = event.diagnostics + failure.diagnostics,
                )
            } else event
        }
    }
}
