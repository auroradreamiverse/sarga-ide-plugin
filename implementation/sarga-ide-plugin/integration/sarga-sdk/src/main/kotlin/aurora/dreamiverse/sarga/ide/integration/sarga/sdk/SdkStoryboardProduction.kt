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
        val payload = productionSelection(id)
        if (operation.isCancelled) return sdkCancelled()
        return when (val result = requests.start("storyboards.produce", payload)) {
            is Result.Failure -> result
            is Result.Success -> observe(operation, result.value, id)
        }
    }

    private fun productionSelection(id: String): Map<String, Any> {
        val action = request.action
        val review = action.review
        return buildMap {
            putAll(request.board.payload(id))
            put("actionId", action.id)
            put("profileId", action.profile)
            put("shotIds", review?.shotIds ?: listOfNotNull(action.shotId))
            put(
                "review",
                mapOf(
                    "planId" to (review?.planId ?: action.id),
                    "planRevision" to (review?.planRevision ?: action.revision),
                    "authorizationRef" to UUID.randomUUID().toString(),
                ),
            )
            if (review != null) {
                put("actionRevision", action.revision)
                put("entryIds", review.entryIds)
                review.sequenceId?.let { put("sequenceId", it) }
            }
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
        if (action.review?.sequenceId != null || reply.hasNonNull("actionRevision")) {
            require(sdkIdeText(reply, "actionRevision") == action.revision) {
                "Sarga completed a different storyboard action revision."
            }
        }
        val entries = selectedEntries().ifEmpty { listOf(action.shotId) }
        val shots =
            reply.items("shots").map { row ->
                if (row.hasNonNull("shotId")) sdkIdeText(row, "shotId") else null
            }
        require(shots == entries) {
            "Sarga completed a different set of storyboard entries."
        }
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
            val board = receipt.get("board")?.takeUnless(JsonNode::isNull) ?: return@mapNotNull null
            val expected =
                mapOf(
                    "boardId" to id,
                    "boardRevision" to request.board.identity,
                    "actionId" to request.action.id,
                )
            require(expected.all { (key, value) -> sdkIdeText(board, key) == value }) {
                "Sarga returned a receipt for a different storyboard action."
            }
            val shot = board.path("shotId").textValue()
            require(request.action.shotId?.let { it == shot } != false) {
                "Sarga returned a receipt for a different storyboard shot."
            }
            val entries = selectedEntries()
            require(shot == null || entries.isEmpty() || shot in entries) {
                "Sarga returned a receipt for an unreviewed storyboard entry."
            }
            validateReceiptProfile(receipt, board)
            val ref =
                SdkReceiptRecord(
                    receipt,
                    scope,
                    "current",
                ).summary(checkNotNull(request.board.target), emptyList()).ref
            require(ref.nativeOperationId == nativeId) { "Sarga returned a receipt from another production run." }
            val projected = ref.copy(producer = operationId)
            val previous = outputs.putIfAbsent(checkNotNull(projected.receiptId), projected)
            require(previous == null || previous == projected) { "Sarga changed an output receipt during production." }
            projected
        }

    private fun selectedEntries(): List<String> =
        request.action.review?.let { it.shotIds + it.entryIds }.orEmpty().distinct().ifEmpty {
            listOfNotNull(request.action.shotId)
        }

    private fun validateReceiptProfile(
        receipt: JsonNode,
        board: JsonNode,
    ) {
        val action = request.action
        val preview = board.get("preview")?.takeUnless(JsonNode::isNull)
        if (action.review?.sequenceId != null && sdkIdeText(receipt, "format") == "unreal.storyboard.media") {
            require(sdkIdeText(receipt, "profileId") == action.profile && preview != null) {
                "Sarga returned a receipt for a different storyboard profile."
            }
            require(sdkIdeText(preview, "profileId") == action.profile) {
                "Sarga returned a preview of a different storyboard profile."
            }
        }
        if (preview != null) {
            require(sdkIdeText(preview, "actionRevision") == action.revision) {
                "Sarga returned a preview of a different storyboard action."
            }
        }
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
