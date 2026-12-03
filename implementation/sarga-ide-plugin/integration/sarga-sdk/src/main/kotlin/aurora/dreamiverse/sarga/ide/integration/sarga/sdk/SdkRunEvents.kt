package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Maps the native run and process references while retaining exact build and destination attribution. */
internal class SdkRunEvents(
    private val channel: SdkConnection,
    private val review: SdkReviewedRun,
    private val reference: SdkIdeOperation,
    private val operation: SdkOperation<RunSession>,
) {
    private val build = requireNotNull(review.plan.resolvedBuild)
    private var role: RunRef? = null

    fun observe(onRun: (RunRef) -> Unit): Result<RunSession> {
        operation.cancelThrough(reference::cancel)
        val terminal = reference.observe { event -> publish(event, onRun) }
        val diagnostics = sdkIdeDiagnostics(terminal)
        val phase =
            when (sdkIdeText(terminal, "status")) {
                "ok" -> OperationPhase.COMPLETED
                "cancelled" -> OperationPhase.CANCELLED
                else -> OperationPhase.FAILED
            }
        val snapshot = terminal.get("result")?.let { session(it, phase, onRun) }
        val output = snapshot?.outputs.orEmpty() + snapshot?.logs.orEmpty()
        val result =
            if (phase == OperationPhase.COMPLETED) {
                Result.success(requireNotNull(snapshot) { "Sarga ended without returning the launched role." })
            } else {
                require(diagnostics.isNotEmpty()) { "Sarga ended the run without a diagnostic." }
                Result.failure(diagnostics)
            }
        if (snapshot != null) operation.publish("launch", phase, snapshot, output, diagnostics)
        operation.finishNative(phase, result, output, diagnostics)
        return result
    }

    private fun publish(
        event: JsonNode,
        onRun: (RunRef) -> Unit,
    ) {
        val phase = OperationPhase.RUNNING
        val state = sdkIdeText(event, "state")
        val snapshot = event.get("result")?.let { session(it, phase, onRun) }
        operation.publish(state, phase, snapshot, snapshot?.outputs.orEmpty(), sdkIdeDiagnostics(event))
    }

    private fun session(
        record: JsonNode,
        phase: OperationPhase,
        onRun: (RunRef) -> Unit,
    ): RunSession? {
        require(
            sdkIdeText(record, "buildReceiptId") == build.receiptId &&
                sdkIdeText(record, "inputDigest") == build.identity &&
                sdkIdeText(record, "destinationId") == review.plan.destination.id &&
                sdkIdeText(record, "entryId") == review.entry && sdkIdeText(record, "roleId") == review.role &&
                sdkIdeText(record.required("operation"), "operationId") == reference.id,
        ) { "Sarga returned a run for a different launch selection." }
        val process = record.path("processRef").textValue() ?: return null
        val current =
            RunRef(
                operation.id,
                build,
                review.plan.destination.id,
                review.role,
                process,
                sdkIdeText(record, "runId"),
                reference.id,
                review.entry,
                review.review,
            )
        val previous = role
        require(previous == null || previous == current) { "Sarga changed the identity of the launched role." }
        if (previous == null) {
            role = current
            onRun(current)
        }
        val logUris = record.strings("logReferences").map(::URI)
        val running = phase == OperationPhase.RUNNING
        val logs = if (running) emptyList() else logUris.map(::log)
        val outputs = record.items("receipts").map(::output)
        return RunSession(
            operation.id,
            review.plan,
            listOf(current),
            phase,
            logs,
            if (running) logUris.map { workspaceFile(it).toUri() } else emptyList(),
            sdkIdeText(record, "readiness"),
            outputs,
            record.path("installReceiptId").textValue(),
        )
    }

    private fun output(record: JsonNode): ArtefactRef {
        require(
            sdkIdeText(record, "operationId") == reference.id &&
                sdkIdeText(record, "targetId") == review.scope.target.sdkTargetId() &&
                build.receiptId in record.strings("dependencyReceiptIds"),
        ) { "Sarga returned a receipt for a different run." }
        val uri = URI(sdkIdeText(record, "uri"))
        val digest = sdkIdeText(record, "digest")
        require(artefactDigest(workspaceFile(uri)) == digest) { "A run output no longer matches its SDK receipt." }
        val ref =
            ArtefactRef(
                uri,
                sdkIdeText(record, "format"),
                digest,
                review.plan.request.target,
                operation.id,
                null,
                sdkIdeText(record, "receiptId"),
                reference.id,
            )
        channel.artefacts.record(ref)
        return ref
    }

    private fun log(uri: URI): ArtefactRef =
        ArtefactRef(uri, "log", artefactDigest(workspaceFile(uri)), review.plan.request.target, operation.id, null)

    private fun workspaceFile(uri: URI): Path {
        val saved = Path.of(uri).toRealPath()
        require(saved.startsWith(review.scope.root) && Files.isRegularFile(saved)) {
            "The SDK run output is outside the selected Sarga project."
        }
        return saved
    }
}
