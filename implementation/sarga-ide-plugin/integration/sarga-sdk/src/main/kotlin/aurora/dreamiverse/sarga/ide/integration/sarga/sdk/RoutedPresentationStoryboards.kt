package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BoardCutBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimeline
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode

/** Routes workspace editorial operations to the standalone installed host. */
internal class RoutedPresentationStoryboards(
    private val bindings: PresentationBindings,
) : PresentationStoryboardAccess {
    private val exports = PresentationStoryboardExport(bindings)

    override fun boards(workspace: WorkspaceRef, cursor: String?): Result<Page<StoryboardView>> = presentationResult {
        val host = bindings.open(workspace).presentationValue()
        catalogue(host, cursor, revision = null)
    }

    override fun open(board: PresentationBoardRef): Result<StoryboardView> = presentationResult {
        val host = bindings.bound(board.session).presentationValue()
        val summary = findSummary(host, board)
        val rows = pages { cursor ->
            val filter = buildMap {
                putAll(board.wire())
                board.entryId?.let { put("entryId", it) }
                cursor?.let { put("cursor", it) }
            }
            host.query("storyboards.query", filter, board.boardRevision).presentationValue()
        }
        PresentationStoryboardRecords(host.ref).board(board, summary, rows)
    }

    override fun resolveTimeline(query: PresentationTimelineQuery): Result<PresentationTimeline> = presentationResult {
        val selection = query.selection
        val host = bindings.bound(selection.board.session).presentationValue()
        val payload = buildMap {
            put("selection", selection.wire())
            query.window?.let { put("window", it.wire()) }
            query.cursor?.let { put("cursor", it) }
        }
        val record = host.query("storyboards.timeline.resolve", payload, selection.timingRevision).presentationValue()
        PresentationStoryboardRecords(host.ref).timeline(selection, record)
    }

    override fun openView(selection: PresentationViewSelection): Result<PresentationViewRef> = presentationResult {
        val timing = selection.timing
        if (timing == null) {
            val board = open(selection.board).presentationValue()
            val image = if (selection.board.entryId == null) board.thumbnail else board.shots.singleOrNull()?.media?.firstOrNull()
            val uri = image?.uri ?: throw PresentationFailure(listOf(sdkDiagnostic(
                "PRESENTATION_VIEW_UNAVAILABLE", "The selected board or panel has no authored image.",
            )))
            PresentationViewRef(uri, checkNotNull(board.presentationBoard))
        } else {
            val host = bindings.bound(selection.board.session).presentationValue()
            val payload = buildMap {
                put("selection", timing.wire())
                put("timelineDigest", checkNotNull(selection.timelineDigest))
                selection.startTick?.let { put("startTick", it) }
            }
            val record = host.query("storyboards.playback.open", payload, timing.timingRevision).presentationValue()
            val snapshot = PresentationStoryboardRecords(host.ref).playback(selection.board, record.required("snapshot"))
            require(snapshot.ref.timelineDigest == selection.timelineDigest)
            PresentationViewRef(checkNotNull(record.uri("viewUri")), selection.board, snapshot)
        }
    }

    override fun controlPlayback(request: PresentationPlaybackRequest): Result<PresentationPlaybackSnapshot> = presentationResult {
        val ref = request.ref
        val host = bindings.bound(ref.board.session).presentationValue()
        val payload = buildMap {
            put("playback", ref.wire())
            put("command", request.command.wire())
            request.expectedStateRevision?.let { put("expectedStateRevision", it) }
        }
        val record = host.query("storyboards.playback.control", payload).presentationValue()
        PresentationStoryboardRecords(host.ref).playback(ref.board, record).also { require(it.ref == ref) }
    }

    override fun exportPlan(selection: PresentationExportSelection): Result<PresentationExportPlan> = exports.plan(selection)

    override fun export(review: PresentationExportReview): Operation<PresentationReceiptRef> = exports.submit(review)

    override fun openReceipt(workspace: WorkspaceRef, ref: PresentationReceiptRef): Result<PresentationReceiptView> = presentationResult {
        require(ref.ownerKind == StoryboardReceiptOwner.PRESENTATION && ref.workspace == workspace.root) {
            "A saved output must be opened in its issuing workspace and host."
        }
        val host = bindings.open(workspace).presentationValue()
        val result = host.query("receipts.open", mapOf("receipt" to mapOf(
            "ownerKind" to ref.ownerKind.wireId, "receiptId" to ref.receiptId, "digest" to ref.digest,
        ))).presentationValue()
        require(PresentationStoryboardRecords(host.ref).receipt(result.required("receipt")) == ref)
        PresentationReceiptView(ref, result.uri("mediaUri"), result.requiredText("availability"))
    }

    override fun nativeBindings(board: PresentationBoardRef): Result<Map<String, BoardCutBinding>> = presentationResult {
        val host = bindings.bound(board.session).presentationValue()
        val revision = requireNotNull(board.boardRevision)
        val payload = board.wire() + board.entryId?.let { mapOf("entryId" to it) }.orEmpty()
        val reply = host.query("storyboards.native.bindings", payload, revision).presentationValue()
        val records = PresentationStoryboardRecords(host.ref)
        val rows = reply.items("items")
        rows.associate { row ->
            val binding = records.binding(row.required("boardBinding"))
            require(binding.boardRevision == revision && binding.document.pin.sha256 == board.sourceDigest)
            require(binding.boardKey.qualifiedId() == board.boardId)
            val requestedEntry = board.entryId
            require(requestedEntry == null || binding.entries.single().let {
                it.entryId == requestedEntry && (board.entryRevision == null || it.entryRevision == board.entryRevision)
            })
            row.requiredText("actionId") to binding
        }.also { require(it.size == rows.size()) }
    }

    private fun findSummary(host: PresentationHost, board: PresentationBoardRef): StoryboardView {
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = catalogue(host, cursor, board.catalogueRevision)
            page.items.singleOrNull { it.presentationBoard?.boardId == board.boardId }?.let { return it }
            cursor = page.next
            require(cursor == null || seen.add(cursor)) { "Presentation repeated a catalogue cursor." }
        } while (cursor != null)
        throw PresentationFailure(listOf(sdkDiagnostic("STORYBOARD_NOT_FOUND", "The selected board is not in this catalogue.")))
    }

    private fun catalogue(host: PresentationHost, cursor: String?, revision: String?): Page<StoryboardView> {
        val payload = cursor?.let { mapOf("cursor" to it) }.orEmpty()
        val result = host.query("storyboards.query", payload, revision).presentationValue()
        return PresentationStoryboardRecords(host.ref).catalogue(result)
    }

    private fun pages(query: (String?) -> JsonNode): List<JsonNode> {
        val found = mutableListOf<JsonNode>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = query(cursor)
            found.add(page)
            cursor = page.storyboardCursor()
            require(cursor == null || seen.add(cursor)) { "Presentation repeated an entry cursor." }
        } while (cursor != null)
        return found
    }
}

internal fun PresentationBoardRef.wire(): Map<String, String> =
    mapOf("boardId" to boardId) + boardRevision?.let { mapOf("boardRevision" to it) }.orEmpty()

internal fun PresentationTimingSelection.wire(): Map<String, String> = board.wire() + mapOf(
    "timingRevision" to timingRevision,
    "sourceDigest" to checkNotNull(board.sourceDigest),
)

internal fun StoryboardTickRange.wire(): Map<String, Long> = mapOf("start" to start, "endExclusive" to endExclusive)

private fun PresentationPlaybackRef.wire(): Map<String, String> = board.wire() + mapOf(
    "hostKind" to "presentation",
    "hostGeneration" to board.session.hostGeneration,
    "timelineDigest" to timelineDigest,
    "playbackId" to playbackId,
)

private fun PresentationPlaybackCommand.wire(): Map<String, Any> = when (this) {
    PresentationPlaybackCommand.Snapshot -> mapOf("kind" to "snapshot")
    PresentationPlaybackCommand.Play -> mapOf("kind" to "play")
    PresentationPlaybackCommand.Pause -> mapOf("kind" to "pause")
    PresentationPlaybackCommand.Close -> mapOf("kind" to "close")
    PresentationPlaybackCommand.ClearLoop -> mapOf("kind" to "clearLoop")
    is PresentationPlaybackCommand.Seek -> mapOf("kind" to "seek", "tick" to tick)
    is PresentationPlaybackCommand.Step -> mapOf("kind" to "step", "direction" to if (next) "next" else "previous")
    is PresentationPlaybackCommand.SetLoop -> mapOf("kind" to "setLoop", "range" to range.wire())
}

internal class PresentationFailure(val diagnostics: List<Diagnostic>) : IllegalArgumentException()

internal fun <T> Result<T>.presentationValue(): T = when (this) {
    is Result.Success -> value
    is Result.Failure -> throw PresentationFailure(diagnostics)
}

internal inline fun <T> presentationResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (failure: PresentationFailure) {
    Result.failure(failure.diagnostics)
} catch (failure: Exception) {
    sdkFailure("PRESENTATION_RESPONSE_INVALID", failure)
}
