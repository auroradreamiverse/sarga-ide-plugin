package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/** Tracks exact board output receipts while the SDK owns stage execution and cancellation. */
internal class SdkStoryboardProduction(
    private val scope: SdkBuildScope,
    private val requests: SdkIdeRequests,
    private val request: StoryboardProductionRequest,
) {
    private val outputs = linkedMapOf<String, ArtefactRef>()

    fun execute(
        operation: SdkOperation<List<ArtefactRef>>,
        id: String,
    ): Result<List<ArtefactRef>> {
        val payload = storyboardProductionPayload(request, id, UUID.randomUUID().toString())
        if (operation.isCancelled) return sdkCancelled()
        return when (val result = requests.start("storyboards.produce", payload)) {
            is Result.Failure -> result
            is Result.Success -> observe(operation, result.value, id)
        }
    }

    private fun observe(
        operation: SdkOperation<List<ArtefactRef>>,
        native: SdkIdeOperation,
        id: String,
    ): Result<List<ArtefactRef>> {
        operation.cancelThrough(native::cancel)
        val terminal =
            native.observe { record ->
                val stage = sdkIdeText(record, "stageId")
                val state = stagePhase(sdkIdeText(record, "state"))
                val current = remember(record.items("receipts"), native.id, operation.id, id)
                operation.publish(
                    stage,
                    state,
                    snapshot = outputs.values.toList(),
                    outputs = current,
                    diagnostics = sdkIdeDiagnostics(record),
                )
            }
        val state = sdkIdeText(terminal, "status")
        remember(terminal.items("receipts"), native.id, operation.id, id)
        val result =
            if (state == "ok") {
                completed(terminal.required("result"), id)
            } else {
                Result.failure(sdkIdeDiagnostics(terminal))
            }
        val phase =
            when {
                state == "cancelled" -> OperationPhase.CANCELLED
                result is Result.Success -> OperationPhase.COMPLETED
                else -> OperationPhase.FAILED
            }
        operation.finishNative(
            phase,
            result,
            outputs.values.toList(),
            (result as? Result.Failure)?.diagnostics.orEmpty(),
        )
        return result
    }

    private fun completed(
        reply: JsonNode,
        id: String,
    ): Result<List<ArtefactRef>> {
        val action = request.action
        val expected =
            mapOf(
                "boardId" to id,
                "boardRevision" to request.board.identity,
                "actionId" to action.id,
                "profileId" to action.profile,
            )
        require(expected.all { (key, value) -> sdkIdeText(reply, key) == value }) {
            "Sarga completed a different storyboard action."
        }
        val shots = reply.items("shots").map { it.path("shotId").textValue() }
        val selected = action.selection?.let { (it.shotIds + it.entryIds).distinct() } ?: listOfNotNull(action.shotId)
        require(shots == selected.ifEmpty { listOf(null) } &&
            (action.reviewPlan == null || sdkIdeText(reply, "actionRevision") == action.revision)
        ) { "Sarga completed a different set of storyboard entries or review." }
        return if (outputs.isEmpty()) {
            sdkFailure(
                "storyboard.output-missing",
                "The SDK completed production without a retained storyboard receipt.",
            )
        } else {
            Result.success(outputs.values.toList())
        }
    }

    private fun remember(
        receipts: JsonNode,
        nativeId: String,
        operationId: String,
        id: String,
    ): List<ArtefactRef> =
        receipts.mapNotNull { receipt ->
            val board = receipt.get("board") ?: return@mapNotNull null
            val expected =
                mapOf(
                    "boardId" to id,
                    "boardRevision" to request.board.identity,
                    "actionId" to request.action.id,
                )
            require(expected.all { (key, value) -> sdkIdeText(board, key) == value }) {
                "Sarga returned a receipt for a different storyboard action."
            }
            val selected = request.action.selection?.let { it.shotIds + it.entryIds } ?: listOfNotNull(request.action.shotId)
            require(selected.isEmpty() || board.path("shotId").textValue() in selected) {
                "Sarga returned a receipt for a different storyboard shot."
            }
            board.get("preview")?.let { preview ->
                if (request.action.reviewPlan != null) require(sdkIdeText(preview, "actionRevision") == request.action.revision) {
                    "Sarga returned a saved preview from another storyboard review."
                }
            }
            val ref =
                SdkReceiptRecord(
                    receipt,
                    scope,
                    "current",
                ).summary(checkNotNull(request.board.target), emptyList()).ref
            require(ref.nativeOperationId == nativeId) { "Sarga returned a receipt from another production run." }
            ref.copy(producer = operationId).also { outputs[checkNotNull(it.receiptId)] = it }
        }

    private fun stagePhase(state: String): OperationPhase =
        when (state) {
            "running" -> OperationPhase.RUNNING
            "completed" -> OperationPhase.COMPLETED
            "reused" -> OperationPhase.REUSED
            "unexecuted" -> OperationPhase.SKIPPED
            "failed" -> OperationPhase.FAILED
            "cancelled" -> OperationPhase.CANCELLED
            else -> error("Sarga returned an unknown storyboard production stage state: $state.")
        }
}

internal fun storyboardProductionPayload(request: StoryboardProductionRequest, id: String, authorizationRef: String): Map<String, Any> {
    val action = request.action
    val review = action.reviewPlan
    val selection = action.selection
    return request.board.payload(id) +
            mapOf(
                "actionId" to action.id,
                "profileId" to action.profile,
                "shotIds" to (selection?.shotIds ?: listOfNotNull(action.shotId)),
                "review" to
                    mapOf(
                        "planId" to (review?.planId ?: action.id),
                        "planRevision" to (review?.planRevision ?: action.revision),
                        "authorizationRef" to authorizationRef,
                    ),
            ) + buildMap {
                selection?.let {
                    put("actionRevision", action.revision)
                    put("entryIds", it.entryIds)
                    it.nativeSequence?.let { sequence -> put("sequenceId", sequence.sequenceId) }
                }
            }
}
