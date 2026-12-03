package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeInsightsHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeInsightsPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservationRef
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Path

/** Opens a native viewer through the receipt owner's reviewed operation. */
internal class SdkRuntimeInsights(private val channel: SdkConnection) {
    fun plan(ref: ArtefactRef): Result<RuntimeInsightsPlan> = try {
        require(ref.format == "sarga-unreal-insights") { "Select a saved Unreal Insights receipt." }
        val id = checkNotNull(ref.receiptId)
        val requests = requests(ref)
        when (val opened = requests.query("receipts.open", mapOf("receiptId" to id, "expectedDigest" to ref.identity))) {
            is Result.Failure -> opened
            is Result.Success -> review(requests, ref, opened.value)
        }
    } catch (failure: Exception) {
        sdkFailure("sdk.insights-review", failure)
    }

    private fun review(requests: SdkIdeRequests, ref: ArtefactRef, opened: JsonNode): Result<RuntimeInsightsPlan> {
        val record = opened.required("receipt")
        require(sdkIdeText(opened, "availability") == "current" && matches(ref, record)) {
            "The reviewed trace differs from the exact retained receipt."
        }
        val observation = record.path("runtimeCapture").path("observation")
        val sequence = observation.required("sequence")
        require(sequence.isIntegralNumber && sequence.canConvertToLong() && sequence.longValue() > 0)
        val reference = RuntimeObservationRef(sdkIdeText(observation, "ownerGeneration"), observation.settings("binding"),
            sequence.longValue(), sdkIdeText(observation, "profileId"), sdkIdeText(observation, "revision"))
        val query = mapOf("binding" to reference.binding, "topics" to listOf("process"), "observationSequence" to reference.sequence,
            "recordedReceiptId" to checkNotNull(ref.receiptId))
        return when (val inspected = requests.query("runtime.inspect", query)) {
            is Result.Failure -> inspected
            is Result.Success -> {
                require(inspected.value.required("observation") == observation)
                val choice = inspected.value.items("captureOptions").single { sdkIdeText(it, "id") == OPEN }
                if (sdkIdeText(choice, "state") != "supported") Result.failure(sdkIdeDiagnostics(choice, "prerequisites"))
                else Result.success(RuntimeInsightsPlan(ref, reference, sdkIdeText(choice, "reviewRevision")))
            }
        }
    }

    fun open(plan: RuntimeInsightsPlan, grant: ActionGrant) =
        SdkOperation<RuntimeInsightsHandoff>(OPEN) {
            val ref = plan.receipt
            val target = checkNotNull(ref.target)
            if (!grant.approvesSdkAction(target, OPEN, plan.reviewRevision)) {
                return@SdkOperation sdkFailure("sdk.unapproved", "Approve the exact saved trace before opening Unreal Insights.")
            }
            val requests = requests(ref)
            val observation = plan.observation
            val id = checkNotNull(ref.receiptId)
            val payload = mapOf("kind" to OPEN, "binding" to observation.binding, "profileId" to observation.profileId,
                "observationSequence" to observation.sequence, "settings" to emptyMap<String, String>(),
                "observation" to observation, "sourceReceipt" to mapOf("receiptId" to id, "digest" to ref.identity),
                "review" to mapOf("planId" to id, "planRevision" to plan.reviewRevision, "authorizationRef" to grant.confirmation))
            if (isCancelled) return@SdkOperation sdkCancelled()
            when (val started = requests.start("runtime.capture", payload)) {
                is Result.Failure -> started
                is Result.Success -> {
                    val operation = started.value
                    cancelThrough(operation::cancel)
                    val reply = operation.observe {}
                    if (sdkIdeText(reply, "status") != "ok") Result.failure(sdkIdeDiagnostics(reply))
                    else {
                        val result = reply.required("result")
                        require(sdkIdeText(result, "operationId") == operation.id &&
                            sdkIdeText(result, "toolProfileId") == OPEN && matches(ref, result.required("receipt"))) {
                            "Sarga opened a different trace or native tool."
                        }
                        val uri = URI.create(sdkIdeText(result, "nativeUri"))
                        val path = Path.of(uri)
                        val directory = Path.of(target.workspace.root).toRealPath().resolve(".sarga-local/runtime-captures")
                        require(path.parent.parent == directory && path.fileName.toString() == "observation.utrace")
                        Result.success(RuntimeInsightsHandoff(ref, uri, sdkIdeText(result, "processRef")))
                    }
                }
            }
        }

    private fun requests(ref: ArtefactRef): SdkIdeRequests {
        val target = checkNotNull(ref.target)
        require("ide" in channel.commands) { "Select an SDK with reviewed runtime operations." }
        val scope = SdkBuildScope.resolve(target)
        return channel.ideAt(scope.root).projectRequests(scope.target)
    }

    private fun matches(ref: ArtefactRef, record: JsonNode): Boolean =
        sdkIdeText(record, "receiptId") == ref.receiptId && sdkIdeText(record, "digest") == ref.identity &&
            sdkIdeText(record, "format") == ref.format && URI.create(sdkIdeText(record, "uri")) == ref.uri

    private companion object {
        const val OPEN = "unreal-insights.open"
    }
}
