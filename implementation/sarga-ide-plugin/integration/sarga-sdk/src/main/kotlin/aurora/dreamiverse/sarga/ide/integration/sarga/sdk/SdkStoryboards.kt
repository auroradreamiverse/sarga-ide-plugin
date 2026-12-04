package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardNativeSequence
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardNativeClockMapping
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimelinePage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimelineQuery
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
                            page.path("nextCursor").textValue(),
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
            when (val result = entries(requests(scope), board)) {
                is Result.Failure -> {
                    result
                }

                is Result.Success -> {
                    val header = result.value.single { sdkIdeText(it, "entryId") == id }
                    val entries = result.value.filter { it !== header }
                    val view = SdkStoryboardRecords(scope, target).board(header, entries)
                    require(view.board == board) { "Sarga resolved a different storyboard selection." }
                    Result.success(view)
                }
            }
        }

    override fun resolveTimeline(request: StoryboardTimelineQuery): Result<StoryboardTimelinePage> =
        sdkStoryboardResult {
            val board = request.board
            val target = checkNotNull(board.target)
            val scope = saved.scope(target) ?: return@sdkStoryboardResult channel.unsupported("resolved storyboard timing")
            require(board.sdkBoardId() == request.selection.boardId && board.identity == request.selection.boardRevision) {
                "Resolve timing for the exact discovered board revision."
            }
            val payload = buildMap {
                put("selection", request.selection.timingFields())
                put("limit", request.limit)
                request.cursor?.let { put("cursor", it) }
                request.window?.let { put("window", mapOf("start" to it.start, "endExclusive" to it.endExclusive)) }
            }
            when (val response = requests(scope).query("storyboards.timeline.resolve", payload)) {
                is Result.Failure -> response
                is Result.Success -> Result.success(decodeStoryboardTimeline(request, response.value))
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
            val payload = buildMap {
                putAll(board.payload(id))
                selection.shotId?.let { put("shotId", it) }
                selection.selection?.let { pin ->
                    put("selection", buildMap {
                        put("actionId", pin.actionId)
                        put("actionRevision", pin.actionRevision)
                        put("profileId", pin.profileId)
                        put("profileRevision", pin.profileRevision)
                        put("shotIds", pin.shotIds)
                        put("entryIds", pin.entryIds)
                        pin.sequenceId?.let { put("sequenceId", it) }
                        pin.outputFormat?.let { put("outputFormat", it) }
                    })
                }
            }
            val wanted = selection.selection?.let { (it.shotIds + it.entryIds).distinct().singleOrNull() } ?: selection.shotId
            when (val response = requests(scope).query("storyboards.actions.list", payload)) {
                is Result.Failure -> {
                    response
                }

                is Result.Success -> {
                    Result.success(
                        response.value.items("items").map {
                            action(it, id, board.identity, wanted)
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
                    cursor = page.path("nextCursor").textValue()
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
        val selected = row.get("selection")?.let { pin ->
            require(sdkIdeText(pin, "boardId") == id && sdkIdeText(pin, "boardRevision") == revision)
            val native = pin.get("nativeSequence")?.takeUnless(JsonNode::isNull)?.let(::nativeSequence)
            if (native != null) require(native.shotRevisions.keys == pin.strings("shotIds").toSet() &&
                native.entryRevisions.keys == pin.strings("entryIds").toSet() &&
                native.profileId == sdkIdeText(row, "profileId")) { "Sarga returned a different native storyboard selection." }
            StoryboardActionContext(id, revision, sdkIdeText(pin, "targetId"), sdkIdeText(pin, "workflowRef"),
                sdkIdeText(pin, "graphRevision"), sdkIdeText(pin, "profileId"), sdkIdeText(pin, "profileRevision"), sdkIdeText(pin, "inputRevision"),
                pin.strings("shotIds"), pin.strings("entryIds"), pin.required("producerBindings").properties().associate {
                    it.key to checkNotNull(it.value.textValue())
                }, native)
        }
        val review = row.get("reviewPlan")?.let { StoryboardActionReview(sdkIdeText(it, "planId"), sdkIdeText(it, "planRevision")) }
        require((selected == null) == (review == null) && (selected == null ||
            selected.profileId == sdkIdeText(row, "profileId") && selected.workflowRef == sdkIdeText(row, "producingTarget") &&
                (selected.shotIds + selected.entryIds).distinct().singleOrNull() == shot &&
                review?.planRevision == sdkIdeText(row, "actionRevision"))) { "Sarga returned an inconsistent storyboard review." }
        return StoryboardAction(
            sdkIdeText(row, "actionId"),
            sdkIdeText(row, "actionRevision"),
            revision,
            entry,
            sdkIdeText(row, "profileId"),
            sdkIdeText(row, "producingTarget"),
            sdkIdeDiagnostics(row, "prerequisites"),
            review,
            selected,
        )
    }

    private fun nativeSequence(pin: JsonNode): StoryboardNativeSequence {
        val parameters = pin.required("parameters")
        val range = parameters.required("sequenceRange")
        val clock = parameters.required("clock")
        fun long(record: JsonNode, name: String) = record.required(name).let {
            require(it.isIntegralNumber && it.canConvertToLong()) { "Invalid native storyboard integer: $name." }
            it.longValue()
        }
        fun revisions(name: String) = parameters.required(name).properties()
            .associate { it.key to checkNotNull(it.value.textValue()) }
        val kind = sdkIdeText(pin, "stageKind")
        require(kind in setOf("sarga.unreal.cutscene@1", "sarga.unreal.animatic@1"))
        val timing = parameters.get("timing")?.takeUnless(JsonNode::isNull)?.let {
            StoryboardNativeClockMapping(sdkIdeText(it, "profileId"), sdkIdeText(it, "profileRevision"), long(it, "sequenceOriginTick"),
                long(it, "boardOriginTick"), long(it, "sequenceTicks"), long(it, "boardTicks"))
        }
        return StoryboardNativeSequence(kind, sdkIdeText(pin, "projectReceiptId"), sdkIdeText(pin, "projectRevision"),
            sdkIdeText(pin, "engineRevision"), sdkIdeText(parameters, "sequenceId"), sdkIdeText(parameters, "sequenceRevision"),
            sdkIdeText(parameters, "projectId"), sdkIdeText(parameters, "profileId"), sdkIdeText(parameters, "profileRevision"),
            sdkIdeText(parameters, "objectRef"), sdkIdeText(parameters, "mapRef"), sdkIdeText(parameters, "presetRef"),
            sdkIdeText(parameters, "outputFormat"), Math.toIntExact(long(parameters, "outputFormatVersion")), long(range, "start"),
            long(range, "endExclusive"), long(clock, "ticksPerSecond"), long(clock, "originTick"),
            revisions("shotRevisions"), revisions("entryRevisions"), timing)
    }

    private companion object {
        const val BOARD_PAGE_SIZE = 100
    }
}

internal fun ArtefactRef.payload(boardId: String): Map<String, String> =
    mapOf("boardId" to boardId, "boardRevision" to identity)

@Suppress("TooGenericExceptionCaught")
private inline fun <T> sdkStoryboardResult(action: () -> Result<T>): Result<T> =
    try {
        action()
    } catch (failure: Exception) {
        sdkFailure("sdk.storyboard", failure, "The selected Sarga SDK could not answer the storyboard request.")
    }
