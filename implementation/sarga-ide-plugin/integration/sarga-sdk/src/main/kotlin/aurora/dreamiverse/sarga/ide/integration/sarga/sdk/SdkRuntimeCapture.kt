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
        confirmation: String,
        operation: SdkOperation<RuntimeCapture>,
    ): Result<RuntimeCapture> {
        if (operation.isCancelled) return sdkCancelled()
        val payload =
            buildMap<String, Any> {
                putAll(mapOf(
                "binding" to selected.binding(),
                "kind" to kind,
                "observationSequence" to reviewed.sequence,
                "profileId" to checkNotNull(reviewed.profile),
                "settings" to emptyMap<String, String>(),
                "review" to
                    mapOf(
                        "planId" to checkNotNull(selected.run.nativeRunId),
                        "planRevision" to checkNotNull(reviewed.captureReviewRevisions[kind] ?: reviewed.revision),
                        "authorizationRef" to confirmation,
                    ),
                ))
                reviewed.observation?.let { put("observation", it) }
            }
        return when (val admitted = selected.requests.start("runtime.capture", payload)) {
            is Result.Failure -> admitted
            is Result.Success -> complete(reviewed, kind, operation, admitted.value)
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
        reviewed.observation?.let {
            require(result.required("observation") == sdkIdeJson.valueToTree<JsonNode>(it)) {
                "Sarga returned evidence for a different observation reference."
            }
        }
        val record = result.required("receipt")
        val profile = sdkIdeText(result, "profileId")
        val kind = sdkIdeText(result, "kind")
        val settings = result.settings("effectiveSettings")
        val sequence = result.required("sequence")
        require(
            kind == expectedKind && sequence.isIntegralNumber && sequence.longValue() == reviewed.sequence &&
                settings == reviewed.settings && profile == reviewed.profile,
        ) { "Sarga returned a capture of a different runtime checkpoint." }
        val format = if (kind == "trace") RUNTIME_TRACE_FORMAT else "sarga-$kind"
        return RuntimeCapture(
            selected.run,
            artefact(record, terminal, producer, operationId, format),
            null,
            null,
            profile,
            settings,
            kind,
            reviewed.world,
            reviewed.entity,
            reviewed.sequence,
            reviewed.revision,
        )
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
            format == expectedFormat && sdkIdeText(record, "operationId") == operationId &&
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
