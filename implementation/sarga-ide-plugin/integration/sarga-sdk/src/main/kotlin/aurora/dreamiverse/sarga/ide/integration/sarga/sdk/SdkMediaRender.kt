package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaFrameOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/** Submits a render for the reviewed source graph and retains each SDK frame outcome. */
internal class SdkMediaRender(
    private val scope: SdkBuildScope,
    private val requests: SdkIdeRequests,
    private val request: MediaRequest,
    private val range: MediaRange,
) {
    fun run(
        operation: SdkOperation<RenderResult>,
        source: ArtefactView,
    ): Result<RenderResult> {
        val revision = source.metadata["workflowGraphRevision"]
        if (revision == null) {
            return sdkFailure("media.render-source", "Select a retained output from a reviewed render graph.")
        }
        val selection = request.renderChoice
        return when {
            selection == null || selection.review == null || selection.graphRevision != revision ||
                selection.pass != request.variant || selection.profile != request.profile ||
                selection.prerequisites.isNotEmpty() ||
                selection.ranges.none {
                    it.unit == range.unit && it.start <= range.start &&
                        it.endExclusive >= range.endExclusive
                } -> {
                sdkFailure(
                    "media.render-settings",
                    "Review the exact render product, profile and frame interval before rendering.",
                )
            }

            operation.isCancelled -> {
                sdkCancelled()
            }

            else -> {
                start(operation, source, selection)
            }
        }
    }

    private fun start(
        operation: SdkOperation<RenderResult>,
        source: ArtefactView,
        selection: MediaRenderChoice,
    ): Result<RenderResult> {
        val review = checkNotNull(selection.review)
        val payload =
            mapOf(
                "sourceReceiptId" to checkNotNull(source.ref.receiptId),
                "digest" to source.ref.identity,
                "passId" to selection.pass,
                "profileId" to selection.profile,
                "optionRevision" to selection.revision,
                "ranges" to listOf(range.payload()),
                "review" to
                    mapOf(
                        "planId" to review.planId,
                        "planRevision" to review.planRevision,
                        "authorizationRef" to UUID.randomUUID().toString(),
                    ),
            ) + listOfNotNull(selection.product?.let { "productId" to it })
        return when (val admission = requests.start("media.render", payload)) {
            is Result.Failure -> admission
            is Result.Success -> observe(operation, admission.value, selection)
        }
    }

    private fun observe(
        operation: SdkOperation<RenderResult>,
        native: SdkIdeOperation,
        selection: MediaRenderChoice,
    ): Result<RenderResult> {
        operation.cancelThrough(native::cancel)
        val terminal =
            native.observe { record ->
                operation.publish(
                    sdkIdeText(record, "stageId"),
                    phase(sdkIdeText(record, "state")),
                    diagnostics = sdkIdeDiagnostics(record),
                )
            }
        val status = sdkIdeText(terminal, "status")
        val diagnostics = sdkIdeDiagnostics(terminal)
        val evidence =
            terminal.get("result")?.takeUnless(JsonNode::isNull)?.let { decode(it, native.id, operation.id, selection) }
        val result =
            when {
                status == "ok" && evidence != null -> {
                    Result.success(
                        evidence.copy(
                            diagnostics =
                                diagnostics + evidence.diagnostics,
                        ),
                    )
                }

                status == "ok" -> {
                    sdkFailure("media.render-evidence", "The SDK omitted the frame outcomes.")
                }

                else -> {
                    Result.failure(diagnostics)
                }
            }
        if (evidence != null && result is Result.Failure) {
            operation.publish(
                "media.render.evidence",
                OperationPhase.RUNNING,
                snapshot = evidence,
                outputs = evidence.outputs,
            )
        }
        val finalPhase =
            when {
                status == "cancelled" -> OperationPhase.CANCELLED
                result is Result.Success -> OperationPhase.COMPLETED
                else -> OperationPhase.FAILED
            }
        operation.finishNative(
            finalPhase,
            result,
            evidence?.outputs.orEmpty(),
            (result as? Result.Failure)?.diagnostics.orEmpty(),
        )
        return result
    }

    fun decode(
        reply: JsonNode,
        nativeId: String,
        operationId: String,
        selection: MediaRenderChoice,
    ): RenderResult {
        val source = request.source
        val expected =
            mapOf(
                "sourceReceiptId" to source.receiptId,
                "sourceDigest" to source.identity,
                "passId" to selection.pass,
                "profileId" to selection.profile,
            )
        require(expected.all { (key, value) -> sdkIdeText(reply, key) == value }) {
            "Sarga rendered a different media selection."
        }
        val outcomes =
            reply.items("frames").map { frame ->
                val selected = mediaRange(frame.required("range"))
                require(selected == range) { "Sarga returned a different frame range." }
                val state = sdkIdeText(frame, "state")
                val receipt = frame.get("receipt")?.let { output(it, state, nativeId, operationId, selection) }
                require((receipt != null) == (state == "produced" || state == "reused")) {
                    "Sarga returned frame evidence inconsistent with the render outcome."
                }
                require(state in setOf("produced", "reused", "failed", "cancelled")) {
                    "Sarga returned an unknown frame outcome."
                }
                MediaFrameOutcome(selected, state, receipt, sdkIdeDiagnostics(frame))
            }
        require(outcomes.size == 1) { "Sarga omitted or repeated the selected frame range." }
        return RenderResult(
            request,
            outcomes.mapNotNull {
                it.receipt
            },
            emptyList(),
            outcomes.flatMap { it.diagnostics },
            outcomes,
        )
    }

    private fun output(
        record: JsonNode,
        state: String,
        nativeId: String,
        operationId: String,
        selection: MediaRenderChoice,
    ): ArtefactRef {
        val receipt = SdkReceiptRecord(record, scope, "current").summary(request.target, emptyList())
        val details = record.required("media")
        val ranges = details.items("ranges").map(::mediaRange)
        require(
            request.source.receiptId in receipt.dependencyReceiptIds &&
                sdkIdeText(details, "passId") == selection.pass &&
                sdkIdeText(record, "profileId") == selection.profile &&
                ranges.any {
                    it.contains(range)
                },
        ) { "Sarga returned a render receipt that does not contain the selected frames." }
        require(state == "reused" || receipt.ref.nativeOperationId == nativeId) {
            "Sarga returned a render receipt from a different operation."
        }
        return receipt.ref.copy(producer = operationId)
    }

    private fun phase(state: String): OperationPhase =
        when (state) {
            "running" -> OperationPhase.RUNNING
            "completed" -> OperationPhase.COMPLETED
            "reused" -> OperationPhase.REUSED
            "unexecuted" -> OperationPhase.SKIPPED
            "failed" -> OperationPhase.FAILED
            "cancelled" -> OperationPhase.CANCELLED
            else -> error("Sarga returned an unknown render stage state.")
        }
}
