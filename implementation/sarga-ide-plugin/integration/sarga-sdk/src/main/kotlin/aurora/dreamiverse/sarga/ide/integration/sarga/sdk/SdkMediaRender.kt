package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaFrameOutcome
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderOptionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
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
        val pipeline = source.metadata["pipelineRef"]
        val revision = source.metadata["workflowGraphRevision"]
        if (pipeline == null || revision == null) {
            return sdkFailure("media.render-source", "Select a retained output from a reviewed render graph.")
        }
        val selection = selection()
        return when {
            selection == null -> {
                sdkFailure(
                    "media.render-settings",
                    "Select the render pass and tool profile declared by the source workflow.",
                )
            }

            operation.isCancelled -> {
                sdkCancelled()
            }

            else -> {
                start(operation, source, pipeline, revision, selection)
            }
        }
    }

    private fun start(
        operation: SdkOperation<RenderResult>,
        source: ArtefactView,
        pipeline: String,
        revision: String,
        selection: RenderSelection,
    ): Result<RenderResult> {
        val option = request.renderOption
        val review = option?.reviewPlan
        if (option != null && (review == null || option.sourceReceiptId != source.ref.receiptId ||
                option.sourceDigest != source.ref.identity || option.graphRevision != revision ||
                option.passId != selection.pass || option.profileId != selection.profile ||
                option.prerequisites.isNotEmpty() || option.allowedRanges.none {
                    it.unit == range.unit && it.start <= range.start && it.endExclusive >= range.endExclusive
                })
        ) return sdkFailure("media.render-review", "Review the exact render product, profile and frame interval.")
        val payload =
            mapOf(
                "sourceReceiptId" to checkNotNull(source.ref.receiptId),
                "digest" to source.ref.identity,
                "passId" to selection.pass,
                "profileId" to selection.profile,
                "ranges" to listOf(range.payload()),
                "review" to
                    mapOf(
                        "planId" to (review?.planId ?: pipeline),
                        "planRevision" to (review?.planRevision ?: revision),
                        "authorizationRef" to UUID.randomUUID().toString(),
                    ),
            ) + if (option == null) emptyMap() else buildMap {
                option.productId?.let { put("productId", it) }
                put("optionRevision", option.optionRevision)
            }
        return when (val admission = requests.start("media.render", payload)) {
            is Result.Failure -> admission
            is Result.Success -> observe(operation, admission.value, selection)
        }
    }

    private fun selection(): RenderSelection? {
        val pass = request.variant ?: return null
        val profile = request.profile
        return profile?.let { RenderSelection(pass, it) }
    }

    private fun observe(
        operation: SdkOperation<RenderResult>,
        native: SdkIdeOperation,
        selection: RenderSelection,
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
        val evidence = terminal.get("result")?.let { decode(it, native.id, operation.id, selection) }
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

    private fun decode(
        reply: JsonNode,
        nativeId: String,
        operationId: String,
        selection: RenderSelection,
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
        selection: RenderSelection,
    ): ArtefactRef {
        val receipt = SdkReceiptRecord(record, scope, "current").summary(request.target, emptyList())
        val details = record.required("media")
        val ranges = details.items("ranges").map(::mediaRange)
        require(
            request.source.receiptId in receipt.dependencyReceiptIds &&
                sdkIdeText(details, "passId") == selection.pass &&
                sdkIdeText(record, "profileId") == selection.profile &&
                ranges.any {
                    it.unit == range.unit && it.start <= range.start && it.endExclusive >= range.endExclusive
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

    private data class RenderSelection(
        val pass: String,
        val profile: String,
    )
}


internal fun readRenderOptions(
    requests: SdkIdeRequests,
    source: ArtefactView,
    selection: MediaRenderOptionSelection?,
    cursor: String?,
    limit: Int,
): Result<Page<MediaRenderOption>> {
    val graph = source.metadata["workflowGraphRevision"] ?: return sdkFailure(
        "media.render-source", "Select an output from a reviewed render graph.")
    val receiptId = checkNotNull(source.ref.receiptId)
    val payload = buildMap {
        put("sourceReceipt", mapOf("receiptId" to receiptId, "digest" to source.ref.identity))
        put("graphRevision", graph)
        put("limit", limit)
        cursor?.let { put("cursor", it) }
        selection?.let { put("selection", mapOf("optionId" to it.optionId, "optionRevision" to it.optionRevision,
            "ranges" to it.ranges.map(MediaRange::payload))) }
    }
    return when (val reply = requests.query("media.render.options", payload)) {
        is Result.Failure -> reply
        is Result.Success -> Result.success(decodeRenderOptionPage(reply.value, receiptId, source.ref.identity, graph, selection, limit))
    }
}

internal fun decodeRenderOptionPage(
    row: JsonNode,
    receiptId: String,
    digest: String,
    graph: String,
    selection: MediaRenderOptionSelection?,
    limit: Int,
): Page<MediaRenderOption> {
    val options = row.items("items").map { item ->
        val pin = item.required("sourceReceipt")
        require(sdkIdeText(pin, "receiptId") == receiptId &&
            sdkIdeText(pin, "digest") == digest && sdkIdeText(item, "graphRevision") == graph
        ) { "Sarga returned a render option for a different source or graph." }
        val id = sdkIdeText(item, "optionId")
        val revision = sdkIdeText(item, "optionRevision")
        val plan = item.get("reviewPlan")?.let { MediaRenderReview(sdkIdeText(it, "planId"), sdkIdeText(it, "planRevision")) }
        require(selection == null || (selection.optionId == id && selection.optionRevision == revision && plan != null))
        MediaRenderOption(id, revision, receiptId, digest, graph, sdkIdeText(item, "inputRevision"),
            sdkIdeText(item, "passId"), item.path("productId").textValue(), item.strings("planes"),
            sdkIdeText(item, "profileId"), sdkIdeText(item, "profileRevision"), mediaTimebase(item.required("clock")),
            item.items("allowedRanges").map(::mediaRange), item.strings("formats"), sdkIdeDiagnostics(item, "prerequisites"), plan)
    }
    require(options.size <= limit && (selection == null || options.size == 1))
    return Page(options, row.path("nextCursor").textValue(), sdkIdeText(row, "revision"))
}
