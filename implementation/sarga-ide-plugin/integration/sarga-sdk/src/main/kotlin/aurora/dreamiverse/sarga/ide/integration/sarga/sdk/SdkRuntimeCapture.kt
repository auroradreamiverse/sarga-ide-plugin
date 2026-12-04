package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Admits a reviewed SDK capture and verifies the native capture receipt before publishing it. */
internal class SdkRuntimeCapture(
    private val channel: SdkConnection,
    private val selected: SdkRunBinding,
) {
    fun capture(
        reviewed: RuntimeObservation,
        kind: String,
        operation: SdkOperation<RuntimeCapture>,
    ): Result<RuntimeCapture> {
        if (operation.isCancelled) return sdkCancelled()
        val payload = captureSelection(reviewed, kind)
        return when (val admitted = selected.requests.start("runtime.capture", payload)) {
            is Result.Failure -> admitted
            is Result.Success -> complete(reviewed, kind, operation, admitted.value)
        }
    }

    private fun captureSelection(
        reviewed: RuntimeObservation,
        kind: String,
    ): Map<String, Any> {
        val profile = checkNotNull(reviewed.profile)
        val revision = checkNotNull(reviewed.revision)
        val captureReview = reviewed.captureReviewRevisions?.getValue(kind)
        return buildMap {
            put("binding", selected.binding())
            put("kind", kind)
            put("observationSequence", reviewed.sequence)
            put("profileId", profile)
            put("settings", emptyMap<String, String>())
            reviewed.entity?.let { put("entityId", it) }
            reviewed.captureOptions
                .singleOrNull { it.id == kind }
                ?.frame
                ?.let { put("frame", it) }
            put(
                "review",
                selected.approval(checkNotNull(selected.run.nativeRunId), captureReview ?: revision),
            )
            if (captureReview != null) {
                put("observation", selected.observationReference(reviewed.sequence, profile, revision))
            }
        }
    }

    private fun complete(
        reviewed: RuntimeObservation,
        kind: String,
        operation: SdkOperation<RuntimeCapture>,
        native: SdkIdeOperation,
    ): Result<RuntimeCapture> {
        operation.cancelThrough(native::cancel)
        val terminal =
            native.observe { record ->
                operation.publish(kind, OperationPhase.RUNNING, diagnostics = sdkIdeDiagnostics(record))
            }
        val status = sdkIdeText(terminal, "status")
        val diagnostics = sdkIdeDiagnostics(terminal)
        val finished =
            when (status) {
                "ok" -> OperationPhase.COMPLETED
                "cancelled" -> OperationPhase.CANCELLED
                else -> OperationPhase.FAILED
            }
        val capture =
            if (finished ==
                OperationPhase.COMPLETED
            ) {
                receipt(terminal, reviewed, kind, operation.id, native.id)
            } else {
                null
            }
        capture?.let { channel.artefacts.record(it.artefact) }
        val outcome = capture?.let { Result.success(it) } ?: Result.failure(diagnostics)
        operation.finishNative(finished, outcome, listOfNotNull(capture?.artefact), diagnostics)
        return outcome
    }

    private fun receipt(
        terminal: JsonNode,
        reviewed: RuntimeObservation,
        expectedKind: String,
        producer: String,
        operationId: String,
    ): RuntimeCapture {
        val result = terminal.required("result")
        selected.requireBinding(result)
        val record = result.required("receipt")
        val profile = sdkIdeText(result, "profileId")
        val kind = sdkIdeText(result, "kind")
        val settings = result.settings("effectiveSettings")
        val sequence = result.required("sequence")
        val frame = reviewed.captureOptions.singleOrNull { it.id == expectedKind }?.frame
        val capture = record.path("runtimeCapture")
        require(
            kind == expectedKind && sequence.isIntegralNumber && sequence.canConvertToLong() &&
                sequence.longValue() == reviewed.sequence &&
                settings == reviewed.settings && profile == reviewed.profile,
        ) { "Sarga returned a capture of a different runtime checkpoint." }
        require(capture.nonnegativeLong("frame") == frame && capture.get("entityId")?.textValue() == reviewed.entity) {
            "Sarga returned a capture for another frame or entity."
        }
        verifyProvenance(capture, reviewed, kind, profile, settings)
        val format = if (kind == "trace") RUNTIME_TRACE_FORMAT else "sarga-$kind"
        return RuntimeCapture(
            selected.run,
            artefact(record, terminal, producer, operationId, format),
            null,
            frame,
            profile,
            settings,
            kind,
            reviewed.world,
            reviewed.entity,
            reviewed.sequence,
            reviewed.revision,
        )
    }

    private fun verifyProvenance(
        evidence: JsonNode,
        reviewed: RuntimeObservation,
        kind: String,
        profile: String,
        settings: Map<String, String>,
    ) {
        if (evidence.isMissingNode && reviewed.captureReviewRevisions == null) return
        val observation = evidence.required("observation")
        selected.requireBinding(observation)
        require(
            sdkIdeText(evidence, "kind") == kind && evidence.settings("effectiveSettings") == settings &&
                sdkIdeText(observation, "ownerGeneration") == selected.review.hostGeneration &&
                sdkIdeText(observation, "profileId") == profile &&
                sdkIdeText(observation, "revision") == reviewed.revision &&
                observation.nonnegativeLong("sequence") == reviewed.sequence,
        ) { "Sarga returned a capture receipt for a different runtime observation." }
    }

    private fun artefact(
        record: JsonNode,
        terminal: JsonNode,
        producer: String,
        operationId: String,
        expectedFormat: String,
    ): ArtefactRef {
        val format = sdkIdeText(record, "format")
        val id = sdkIdeText(record, "receiptId")
        val digest = sdkIdeText(record, "digest")
        val uri = URI(sdkIdeText(record, "uri"))
        val buildReceipt = checkNotNull(selected.run.build.receiptId)
        require(
            record.isVersionOneCapture() && format == expectedFormat &&
                sdkIdeText(record, "operationId") == operationId &&
                sdkIdeText(record, "targetId") == selected.scope.target.sdkTargetId() &&
                id in terminal.strings("receiptIds") && buildReceipt in record.strings("dependencyReceiptIds"),
        ) { "Sarga returned a receipt for a different runtime capture." }
        val file = Path.of(uri).toRealPath()
        val parent = selected.scope.root.resolve(".sarga-local/runtime-captures")
        require(
            file == Path.of(uri) && file.parent == parent && Files.isRegularFile(file, NOFOLLOW_LINKS) &&
                artefactDigest(file) == digest,
        ) { "The runtime capture file does not match the SDK receipt." }
        return ArtefactRef(uri, format, digest, selected.run.build.target, producer, null, id, operationId)
    }
}
