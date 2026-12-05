package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode

/** Uses the installed CLI to read, review and produce revision-pinned storyboards. */
internal class SdkStoryboards(
    private val channel: SdkConnection,
) : SdkStoryboardAccess {
    private val saved = SdkSavedReceipts(channel)

    override fun boards(
        target: TargetRef,
        cursor: String?,
    ): Result<Page<StoryboardView>> =
        sdkStoryboardResult {
            val scope =
                saved.scope(target) ?: return@sdkStoryboardResult channel.unsupported("typed storyboard catalogue")
            val response = requests(scope).query("storyboards.query", cursor?.let { mapOf("cursor" to it) }.orEmpty())
            when (response) {
                is Result.Failure -> {
                    response
                }

                is Result.Success -> {
                    val page = response.value
                    val records = SdkStoryboardRecords(scope, target)
                    Result.success(
                        Page(
                            page.items("items").map { records.board(it) },
                            page.storyboardCursor(),
                            sdkIdeText(page, "revision"),
                        ),
                    )
                }
            }
        }

    override fun openBoard(board: ArtefactRef): Result<StoryboardView> =
        sdkStoryboardResult {
            val target = checkNotNull(board.target)
            val scope = saved.scope(target)
            val id = board.sdkBoardId()
            if (scope == null ||
                id == null
            ) {
                return@sdkStoryboardResult channel.unsupported("resolved storyboard inspection")
            }
            val requests = requests(scope)
            when (val result = entries(requests, board)) {
                is Result.Failure -> {
                    result
                }

                is Result.Success -> {
                    val header = result.value.single { sdkIdeText(it, "entryId") == id }
                    val entries = result.value.filter { it !== header }
                    val view = SdkStoryboardRecords(scope, target).board(header, entries)
                    require(view.board == board) { "Sarga resolved a different storyboard selection." }
                    SdkStoryboardTimeline(requests).resolve(view)
                }
            }
        }

    override fun actions(selection: StoryboardActionQuery): Result<List<StoryboardAction>> =
        sdkStoryboardResult {
            val board = selection.board
            val scope = saved.scope(checkNotNull(board.target))
            val id = board.sdkBoardId()
            if (scope == null ||
                id == null
            ) {
                return@sdkStoryboardResult channel.unsupported("board-scoped storyboard production")
            }
            val payload = board.payload(id) + selection.shotId?.let { mapOf("shotId" to it) }.orEmpty()
            when (val response = requests(scope).query("storyboards.actions.list", payload)) {
                is Result.Failure -> {
                    response
                }

                is Result.Success -> {
                    Result.success(
                        response.value.items("items").map {
                            action(it, id, board.identity, selection.shotId)
                        },
                    )
                }
            }
        }

    override fun run(
        board: ArtefactRef,
        grant: ActionGrant,
    ): Operation<List<ArtefactRef>> =
        if (board.sdkBoardId() == null) {
            channel.unsupportedOperation("board-scoped storyboard production")
        } else {
            SdkOperation("storyboard.run") {
                sdkFailure("storyboard.action-required", "Select and approve an available SDK storyboard action.")
            }
        }

    override fun produce(request: StoryboardProductionRequest): Operation<List<ArtefactRef>> =
        SdkOperation("storyboard.run") {
            val target = checkNotNull(request.board.target)
            val id = request.board.sdkBoardId()
            val scope = saved.scope(target)
            if (id == null ||
                scope == null
            ) {
                return@SdkOperation channel.unsupported("board-scoped storyboard production")
            }
            if (!request.grant.approvesSdkAction(target, "storyboard.run")) {
                return@SdkOperation sdkFailure("storyboard.unapproved", "Approve the exact storyboard action.")
            }
            SdkStoryboardProduction(scope, requests(scope), request).execute(this, id)
        }

    private fun requests(scope: SdkBuildScope): SdkIdeRequests = channel.ideAt(scope.root).projectRequests(scope.target)

    private fun entries(
        requests: SdkIdeRequests,
        board: ArtefactRef,
    ): Result<List<JsonNode>> {
        val id = checkNotNull(board.sdkBoardId())
        val query = board.payload(id) + mapOf("limit" to BOARD_PAGE_SIZE)
        val entries = mutableListOf<JsonNode>()
        var cursor: String? = null
        var revision: String? = null
        val seen = mutableSetOf<String>()
        do {
            when (
                val reply =
                    requests.query(
                        "storyboards.query",
                        query + cursor?.let { mapOf("cursor" to it) }.orEmpty(),
                    )
            ) {
                is Result.Failure -> {
                    return reply
                }

                is Result.Success -> {
                    val page = reply.value
                    val pin = sdkIdeText(page, "revision")
                    require(revision == null || revision == pin) { "Sarga changed the storyboard while paging." }
                    revision = pin
                    entries += page.items("items").toList()
                    cursor = page.storyboardCursor()
                    require(cursor == null || seen.add(cursor)) { "Sarga repeated a storyboard cursor." }
                }
            }
        } while (cursor != null)
        return Result.success(entries)
    }

    private fun action(
        row: JsonNode,
        id: String,
        revision: String,
        shot: String?,
    ): StoryboardAction {
        val entry = row.path("shotId").textValue()
        require(sdkIdeText(row, "boardId") == id && sdkIdeText(row, "boardRevision") == revision && entry == shot) {
            "Sarga offered an action for a different storyboard or shot revision."
        }
        return StoryboardAction(
            sdkIdeText(row, "actionId"),
            sdkIdeText(row, "actionRevision"),
            revision,
            entry,
            sdkIdeText(row, "profileId"),
            sdkIdeText(row, "producingTarget"),
            sdkIdeDiagnostics(row, "prerequisites"),
            review(row, entry),
        )
    }

    private fun review(
        row: JsonNode,
        shot: String?,
    ): StoryboardActionReview? {
        val plan = row.get("reviewPlan")?.takeUnless(JsonNode::isNull) ?: return null
        val selection = row.required("selection")
        val planRevision = sdkIdeText(plan, "planRevision")
        require(
            planRevision == sdkIdeText(row, "actionRevision") &&
                sdkIdeText(selection, "boardId") == sdkIdeText(row, "boardId") &&
                sdkIdeText(selection, "boardRevision") == sdkIdeText(row, "boardRevision") &&
                sdkIdeText(selection, "profileId") == sdkIdeText(row, "profileId") &&
                sdkIdeText(selection, "workflowRef") == sdkIdeText(row, "producingTarget"),
        ) { "Sarga reviewed a different storyboard action or profile." }
        val shots = selection.strings("shotIds")
        val entries = selection.strings("entryIds")
        require(shot == null || (shots + entries).distinct() == listOf(shot)) {
            "Sarga reviewed a different storyboard entry."
        }
        val parameters = selection.path("nativeSequence").path("parameters")
        return StoryboardActionReview(
            sdkIdeText(plan, "planId"),
            planRevision,
            shots,
            entries,
            parameters.path("sequenceId").textValue(),
        )
    }

    private companion object {
        const val BOARD_PAGE_SIZE = 100
    }
}

internal fun JsonNode.storyboardCursor(): String? =
    if (hasNonNull("nextCursor")) sdkIdeText(this, "nextCursor") else null

internal fun ArtefactRef.payload(boardId: String): Map<String, String> =
    mapOf("boardId" to boardId, "boardRevision" to identity)

@Suppress("TooGenericExceptionCaught")
private inline fun <T> sdkStoryboardResult(action: () -> Result<T>): Result<T> =
    try {
        action()
    } catch (failure: Exception) {
        sdkFailure("sdk.storyboard", failure, "The selected Sarga SDK could not answer the storyboard request.")
    }
