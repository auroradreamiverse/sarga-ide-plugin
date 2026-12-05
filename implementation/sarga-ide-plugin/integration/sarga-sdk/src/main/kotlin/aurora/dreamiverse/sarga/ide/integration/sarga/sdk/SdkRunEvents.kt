package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InstallReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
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
    installed: InstallReceipt?,
) {
    private val build = requireNotNull(review.plan.resolvedBuild)
    private var role: RunRef? = null
    private var readyRole = false
    private var installReceiptId = installed?.receiptId
    private var installation = installed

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
        val snapshot = terminal.get("result")?.takeUnless(JsonNode::isNull)?.let { session(it, phase, onRun) }
        val output = snapshot?.outputs.orEmpty() + snapshot?.logs.orEmpty()
        val result =
            if (phase == OperationPhase.COMPLETED) {
                Result.success(
                    requireNotNull(snapshot?.takeIf { it.roles.isNotEmpty() }) {
                        "Sarga ended without returning the launched role."
                    },
                )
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
        val snapshot = event.get("result")?.takeUnless(JsonNode::isNull)?.let { session(it, phase, onRun) }
        operation.publish(state, phase, snapshot, snapshot?.outputs.orEmpty(), sdkIdeDiagnostics(event))
    }

    private fun session(
        record: JsonNode,
        phase: OperationPhase,
        onRun: (RunRef) -> Unit,
    ): RunSession {
        require(
            sdkIdeText(record, "buildReceiptId") == build.receiptId &&
                sdkIdeText(record, "inputDigest") == build.identity &&
                sdkIdeText(record, "destinationId") == review.plan.destination.id &&
                sdkIdeText(record, "entryId") == review.entry && sdkIdeText(record, "roleId") == review.role &&
                sdkIdeText(record.required("operation"), "operationId") == reference.id,
        ) { "Sarga returned a run for a different launch selection." }
        val state = sdkIdeText(record, "state")
        val readiness = sdkIdeText(record, "readiness")
        val process = record.path("processRef").textValue()
        val logUris = record.strings("logReferences").map(::URI)
        val running = phase == OperationPhase.RUNNING
        val logs = if (running) emptyList() else logUris.map(::log)
        val liveLogs = if (running) logUris.map { workspaceFile(it).toUri() } else emptyList()
        val outputs = record.items("receipts").map(::output)
        rememberInstallation(record)
        if (process != null && state != "installed") retainRole(record, process, readiness, onRun)
        outputs.forEach(channel.artefacts::record)
        return RunSession(
            operation.id,
            review.plan,
            listOfNotNull(role),
            phase,
            logs,
            liveLogs,
            readiness,
            outputs,
            installReceiptId,
            state,
            installation,
        )
    }

    private fun rememberInstallation(record: JsonNode) {
        val receipt = record.get("installation")?.takeUnless(JsonNode::isNull)?.let(SdkRunInstallation(review)::decode)
        val id =
            if (record.hasNonNull("installReceiptId")) {
                sdkIdeText(record, "installReceiptId")
            } else {
                receipt?.receiptId ?: return
            }
        require(installReceiptId == null || installReceiptId == id) {
            "Sarga changed the install receipt of the launched role."
        }
        if (receipt != null) {
            require(receipt.receiptId == id && (installation == null || installation == receipt)) {
                "Sarga changed the installed build or native device during launch."
            }
            installation = receipt
        }
        installReceiptId = id
    }

    private fun retainRole(
        record: JsonNode,
        process: String,
        readiness: String,
        onRun: (RunRef) -> Unit,
    ) {
        val previous = role
        val runId = sdkIdeText(record, "runId")
        val binding =
            record
                .get(
                    "debugBinding",
                )?.takeUnless(JsonNode::isNull)
                ?.let { nativeBinding(it, runId, process) }
        val current =
            RunRef(
                operation.id,
                build,
                review.plan.destination.id,
                review.role,
                process,
                runId,
                reference.id,
                review.entry,
                review.review,
                binding ?: previous?.nativeBinding,
            )
        val becameReady = !readyRole && readiness == "ready" && previous?.canPublishReadyBinding(current) == true
        require(previous == null || previous == current || becameReady) {
            "Sarga changed the identity of the launched role."
        }
        if (readiness == "ready") readyRole = true
        if (previous != current) {
            role = current
            onRun(current)
        }
    }

    private fun RunRef.canPublishReadyBinding(current: RunRef): Boolean {
        val pinned = nativeBinding
        val ready = current.nativeBinding
        return if (pinned == null) {
            copy(processId = current.processId, nativeBinding = ready) == current
        } else {
            pinned.worldId == null && ready?.copy(worldId = null) == pinned &&
                copy(nativeBinding = ready) == current
        }
    }

    private fun nativeBinding(
        record: JsonNode,
        runId: String,
        process: String,
    ): SdkRuntimeBinding {
        require(sdkIdeText(record, "runId") == runId && sdkIdeText(record, "processRef") == process) {
            "Sarga reported runtime binding evidence for a different run or process."
        }
        return SdkRuntimeBinding(
            sdkIdeText(record, "buildFingerprint"),
            sdkIdeText(record, "destinationId"),
            sdkIdeText(record, "roleId"),
            record.get("worldId")?.takeUnless(JsonNode::isNull)?.let { sdkIdeText(record, "worldId") },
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
        return ArtefactRef(
            uri,
            sdkIdeText(record, "format"),
            digest,
            review.plan.request.target,
            operation.id,
            null,
            sdkIdeText(record, "receiptId"),
            reference.id,
        )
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
