package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportEncoding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import com.fasterxml.jackson.databind.JsonNode

/** Submits only an explicitly reviewed export and keeps observation with its issuing host. */
internal class PresentationStoryboardExport(private val bindings: PresentationBindings) {
    fun plan(selection: PresentationExportSelection): Result<PresentationExportPlan> = presentationResult {
        val board = selection.timing.board
        val host = bindings.bound(board.session).presentationValue()
        val payload = board.wire() + mapOf("exportSelection" to mapOf(
            "timelineDigest" to selection.timelineDigest,
            "destination" to selection.destination,
            "window" to selection.selectedRange.wire(),
            "encoding" to selection.encoding.wire(),
        ))
        val reply = host.query("storyboards.actions.list", payload, board.boardRevision).presentationValue()
        val action = reply.items("items").singleOrNull { it.requiredText("actionId") == EXPORT_ACTION }
            ?: throw PresentationFailure(listOf(sdkDiagnostic("PRESENTATION_EXPORT_UNAVAILABLE", "The board does not offer an animatic export.")))
        val diagnostics = sdkIdeDiagnostics(action, "prerequisites")
        if (diagnostics.isNotEmpty()) throw PresentationFailure(diagnostics)
        val plan = action.required("reviewPlan")
        val reviewed = plan.required("selection")
        require(reviewed.requiredText("boardId") == board.boardId && reviewed.requiredText("boardRevision") == board.boardRevision)
        require(reviewed.requiredText("timelineDigest") == selection.timelineDigest)
        require(reviewed.required("selectedRange").tickRange() == selection.selectedRange)
        require(reviewed.requiredText("destination") == selection.destination)
        require(reviewed.required("encoding") == sdkIdeJson.valueToTree<JsonNode>(selection.encoding.wire()))
        PresentationExportPlan(
            selection, plan.requiredText("planId"), plan.requiredText("planRevision"),
            reviewed.requiredText("inputDigest"), reviewed.requiredText("destination"),
            reviewed.path("previousOutputDigest").textValue(), reviewed.required("clock").clock(),
        )
    }

    fun submit(review: PresentationExportReview): Operation<PresentationReceiptRef> =
        SdkOperation("presentation.export") {
            val operation = this
            presentationResult {
                val plan = review.plan
                val grant = review.grant
                require(grant.trusted && grant.action == EXPORT_ACTION && grant.selectionFingerprint == plan.planRevision &&
                    grant.confirmation.isNotBlank()) { "Approve this exact animatic export plan before running it." }
                val host = bindings.bound(plan.selection.timing.board.session).presentationValue()
                val reviewPin = mapOf("planId" to plan.planId, "planRevision" to plan.planRevision)
                if (operation.isCancelled) sdkCancelled().presentationValue()
                val approved = host.query("review.approve", reviewPin).presentationValue()
                require(reviewPin.all { (key, value) -> approved.requiredText(key) == value })
                val accepted = host.query("storyboards.produce", mapOf(
                    "actionId" to EXPORT_ACTION,
                    "review" to reviewPin + ("authorizationRef" to approved.requiredText("authorizationRef")),
                ), accepted = true).presentationValue()
                val reference = mapOf(
                    "hostKind" to accepted.requiredText("hostKind"),
                    "hostGeneration" to accepted.requiredText("hostGeneration"),
                    "operationId" to accepted.requiredText("operationId"),
                    "admittedRevision" to accepted.requiredText("admittedRevision"),
                )
                require(reference["hostKind"] == "presentation" && reference["hostGeneration"] == host.ref.hostGeneration)
                require(reference["admittedRevision"] == plan.planRevision)
                operation.cancelThrough {
                    when (val cancelled = host.query("operation.cancel", mapOf("operation" to reference))) {
                        is Result.Failure -> cancelled
                        is Result.Success -> Result.success(Unit)
                    }
                }
                var sequence = 0L
                var announced = false
                val result = host.observe(reference) { frame ->
                    when (frame.requiredText("type")) {
                        "accepted" -> {
                            require(!announced && reference.all { (key, value) -> frame.required("operation").requiredText(key) == value })
                            announced = true
                        }
                        "event" -> {
                            val event = frame.required("event")
                            require(announced && event.requiredText("operationId") == reference["operationId"] &&
                                event.long("sequence") == ++sequence)
                            val progress = event.get("progress")?.let {
                                val total = it.long("total")
                                val completed = it.long("completed")
                                require(total > 0 && completed in 0..total)
                                (100.0 * completed / total).toInt()
                            }
                            operation.publish(event.requiredText("state"), OperationPhase.RUNNING, progress = progress)
                        }
                    }
                }.presentationValue()
                val receipt = PresentationStoryboardRecords(host.ref).receipt(result.required("result").required("receipt"))
                require(receipt.ownerKind == StoryboardReceiptOwner.PRESENTATION)
                receipt
            }
        }

    private fun PresentationExportEncoding.wire(): Map<String, Any> = buildMap {
        put("container", container)
        put("videoCodec", videoCodec)
        put("width", width)
        put("height", height)
        put("frameRate", mapOf("numerator" to rateNumerator, "denominator" to rateDenominator))
        audioCodec?.let { put("audioCodec", it) }
        audioSampleRate?.let { put("audioSampleRate", it) }
    }

    private companion object {
        const val EXPORT_ACTION = "export-animatic"
    }
}
