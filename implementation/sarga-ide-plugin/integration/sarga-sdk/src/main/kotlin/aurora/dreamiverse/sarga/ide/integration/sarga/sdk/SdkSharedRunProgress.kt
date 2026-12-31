package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunCounts
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunExit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunScope
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunStep
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

/** Observes public CLI Runs through the installed SDK host without starting or controlling them. */
internal class SdkSharedRunProgress(
    private val channel: SdkConnection,
) : SharedRunAccess {
    override fun listSharedRuns(target: TargetRef): Result<SharedRunCatalogue> =
        scoped(target) { requests, scope ->
            when (val result = requests.query("run.progress.list", emptyMap())) {
                is Result.Failure -> {
                    result
                }

                is Result.Success -> {
                    val runs = result.value.items("items").map(::runIdentity)
                    require(
                        runs.distinctBy(SharedRunIdentity::runId).size == runs.size,
                    ) { "Sarga repeated a live Run UUID." }
                    Result.success(SharedRunCatalogue(scope, runs))
                }
            }
        }

    override fun observeSharedRun(request: SharedRunSelection): Result<Operation<SharedRunRecord>> =
        scoped(request.target) { requests, scope ->
            when {
                request.afterSequence < 0 -> {
                    sdkFailure(
                        "run.progress-cursor",
                        "Select a nonnegative Run progress cursor.",
                    )
                }

                request.scope != scope -> {
                    sdkFailure(
                        "run.progress-scope",
                        "Select a Run from this workspace and SDK revision.",
                    )
                }

                else -> {
                    Result.success(SdkOperation("run.observe") { observe(requests, request) })
                }
            }
        }

    private fun SdkOperation<SharedRunRecord>.observe(
        requests: SdkIdeRequests,
        selection: SharedRunSelection,
    ): Result<SharedRunRecord> {
        val relay =
            SharedRunRelay(selection) { record -> publish("run.observe", OperationPhase.RUNNING, snapshot = record) }
        val payload = mapOf("runId" to selection.runId.toString(), "afterSequence" to selection.afterSequence)
        val reply = requests.stream("run.progress.observe", payload, onStart = ::attach, onRecord = relay::record)
        return relay.result(reply)
    }

    private fun <T> scoped(
        target: TargetRef,
        action: (SdkIdeRequests, SharedRunScope) -> Result<T>,
    ): Result<T> {
        if (target.workspace !=
            channel.workspace
        ) {
            return sdkFailure("run.progress-scope", "Select the active project revision.")
        }
        return try {
            val owner = SdkBuildScope.resolve(target)
            val requests = channel.ideAt(owner.root).workspaceRequests(target.dialect, includeGraph = false)
            val scope = requests.exportScope.second
            action(requests, SharedRunScope(URI(scope.getValue("workspaceUri")), scope.getValue("sdkRevision")))
        } catch (failure: IOException) {
            progressFailure(failure)
        } catch (failure: URISyntaxException) {
            progressFailure(failure)
        } catch (failure: DateTimeParseException) {
            progressFailure(failure)
        } catch (failure: ExecutionException) {
            progressFailure(failure)
        } catch (failure: TimeoutException) {
            progressFailure(failure)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            progressFailure(failure)
        } catch (failure: IllegalArgumentException) {
            progressFailure(failure)
        } catch (failure: IllegalStateException) {
            progressFailure(failure)
        }
    }
}

private class SharedRunRelay(
    private val selection: SharedRunSelection,
    private val publish: (SharedRunRecord) -> Unit,
) {
    private var attached = false
    private var lastSequence = selection.afterSequence
    private var exit: SharedRunRecord? = null
    private var terminal: JsonNode? = null

    fun record(record: JsonNode) {
        require(terminal == null) { "Sarga returned an event after the Run observer ended." }
        val type = sdkIdeText(record, "type")
        if (type == "terminal") {
            terminal = record
            return
        }
        val id = runId(record)
        require(id == selection.runId) { "Sarga returned progress for another Run UUID." }
        val envelope = SharedRunRecord(selection.scope, id)
        if (type == "run.attached") {
            require(!attached) { "Sarga attached the Run observer twice." }
            attached = true
            publish(envelope.copy(attached = runIdentity(record)))
        } else {
            replay(envelope, type, record)
        }
    }

    private fun replay(
        envelope: SharedRunRecord,
        type: String,
        record: JsonNode,
    ) {
        require(attached && exit == null) { "Sarga returned progress outside an attached Run." }
        val sequence = record.number("sequence")
        require(sequence > 0) { "Sarga returned an invalid Run progress sequence." }
        if (sequence <= lastSequence) {
            if (type == "run.finished") {
                require(sequence == lastSequence) { "The requested cursor is beyond the Run's final event." }
                exit = finished(envelope, sequence, record)
            }
            return
        }
        require(sequence - lastSequence == 1L) { "Sarga skipped a Run progress sequence." }
        lastSequence = sequence
        val event =
            when (type) {
                "run.step.declared" -> envelope.copy(sequence = sequence, declaration = step(record))
                "run.step.removed" -> envelope.copy(sequence = sequence, removedStep = sdkIdeText(record, "stepId"))
                "run.step.progress" -> envelope.copy(sequence = sequence, update = update(record))
                "run.finished" -> finished(envelope, sequence, record)
                else -> error("Sarga returned an unknown Run progress record.")
            }
        if (event.exit != null) exit = event
        publish(event)
    }

    fun result(reply: SdkReply): Result<SharedRunRecord> {
        val record = terminal ?: return sdkFailure("run.progress-transport", reply.problem())
        val status = sdkIdeText(record, "status")
        val ended = exit
        return if (ended == null) {
            require(status != "ok") { "Sarga completed observation without a native Run outcome." }
            val diagnostics =
                sdkIdeDiagnostics(record).ifEmpty {
                    val message = "The SDK ended Run observation without a native Run outcome."
                    listOf(sdkDiagnostic("run.progress-ended", message))
                }
            Result.failure(diagnostics)
        } else {
            completed(record, ended, status, reply.exitCode)
        }
    }

    private fun completed(
        record: JsonNode,
        ended: SharedRunRecord,
        status: String,
        transportExit: Int,
    ): Result<SharedRunRecord> {
        val result = record.required("result")
        val code = exitCode(result)
        require(runId(result) == selection.runId && code == ended.exit?.exitCode) { "Sarga completed a different Run." }
        val expected =
            when (code) {
                0 -> "ok" to 0
                130 -> "cancelled" to 130
                else -> "failed" to 1
            }
        require(status == expected.first && transportExit == expected.second) {
            "Sarga returned an inconsistent Run outcome."
        }
        return Result.success(ended)
    }

    private fun finished(
        envelope: SharedRunRecord,
        sequence: Long,
        record: JsonNode,
    ): SharedRunRecord =
        envelope.copy(sequence = sequence, exit = SharedRunExit(exitCode(record), record.number("elapsedMillis")))

    private fun step(record: JsonNode): SharedRunStep {
        val aggregate = record.required("aggregate")
        require(aggregate.isBoolean) { "Sarga did not report whether this step is an aggregate." }
        return SharedRunStep(
            sdkIdeText(record, "stepId"),
            sdkIdeText(record, "label"),
            sdkIdeText(record, "owner"),
            record.path("parentId").textValue(),
            record.strings("dependencies"),
            aggregate.booleanValue(),
        )
    }

    private fun update(record: JsonNode): SharedRunUpdate {
        val counts =
            record.path("progress").takeIf(JsonNode::isObject)?.let {
                SharedRunCounts(it.optionalNumber("completed"), it.optionalNumber("total"), it.path("unit").textValue())
            }
        return SharedRunUpdate(
            sdkIdeText(record, "stepId"),
            SharedRunState.valueOf(sdkIdeText(record, "state").uppercase()),
            record.path("detail").textValue(),
            record.number("elapsedMillis"),
            counts,
        )
    }
}

private fun runIdentity(record: JsonNode): SharedRunIdentity {
    val startedAt = sdkIdeText(record, "startedAt")
    Instant.parse(startedAt)
    return SharedRunIdentity(runId(record), sdkIdeText(record, "kind"), sdkIdeText(record, "target"), startedAt)
}

private fun runId(record: JsonNode): UUID {
    val identity = sdkIdeText(record, "runId")
    return UUID
        .fromString(
            identity,
        ).also { require(it.toString() == identity) { "Sarga returned an invalid Run UUID." } }
}

private fun exitCode(record: JsonNode): Int {
    val code = record.number("exitCode")
    require(code <= Int.MAX_VALUE) { "Sarga returned an invalid process exit code." }
    return code.toInt()
}

private fun JsonNode.number(field: String): Long =
    requireNotNull(optionalNumber(field)) {
        "Sarga did not return $field."
    }

private fun JsonNode.optionalNumber(field: String): Long? {
    val value = path(field)
    if (value.isMissingNode || value.isNull) return null
    require(value.isIntegralNumber && value.canConvertToLong() && value.longValue() >= 0) {
        "Sarga returned an invalid $field."
    }
    return value.longValue()
}

private fun progressFailure(failure: Exception): Result<Nothing> =
    sdkFailure("run.progress", failure, "The installed SDK could not read Run progress.")
