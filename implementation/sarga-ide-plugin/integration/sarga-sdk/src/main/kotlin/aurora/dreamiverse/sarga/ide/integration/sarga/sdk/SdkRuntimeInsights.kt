package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

/** Reopens an exact saved Insights trace through the SDK even after its original run ended. */
internal class SdkRuntimeInsights(
    channel: SdkConnection,
    private val ref: ArtefactRef,
) {
    private val scope = SdkBuildScope.resolve(checkNotNull(ref.target))
    private val requests = channel.ideAt(scope.root).projectRequests(scope.target)
    private val receiptId = checkNotNull(ref.receiptId) { "Select a saved SDK capture receipt." }

    fun open(): Result<Uri> =
        when (
            val opened =
                requests.query(
                    "receipts.open",
                    mapOf(
                        "receiptId" to receiptId,
                        "expectedDigest" to ref.identity,
                    ),
                )
        ) {
            is Result.Failure -> opened
            is Result.Success -> review(opened.value)
        }

    private fun review(opened: JsonNode): Result<Uri> {
        require(ref.format == TRACE_FORMAT) { "Select an Insights trace receipt." }
        val receipt = opened.required("receipt")
        require(sdkIdeText(opened, "availability") == "current" && matches(receipt)) {
            "The saved Insights capture changed."
        }
        val evidence =
            receipt.get("runtimeCapture")?.takeUnless(JsonNode::isNull)
                ?: return sdkFailure(
                    "sdk.runtime-insights-evidence",
                    "This trace receipt has no original runtime observation for handoff.",
                )
        require(sdkIdeText(evidence, "kind") == "unreal-insights") { "Select an Insights trace receipt." }
        val observation = evidence.required("observation")
        val selection =
            mapOf(
                "binding" to observation.required("binding"),
                "topics" to listOf("process"),
                "recordedReceiptId" to receiptId,
            )
        return when (val observed = requests.query("runtime.inspect", selection)) {
            is Result.Failure -> observed
            is Result.Success -> admit(observed.value, observation)
        }
    }

    private fun admit(
        saved: JsonNode,
        observation: JsonNode,
    ): Result<Uri> {
        require(sdkIdeText(saved, "availability") == "saved" && saved.required("observation") == observation) {
            "Sarga reviewed a different saved runtime observation."
        }
        val option = SdkRuntimeRecords.options(saved, null).singleOrNull { it.id == TOOL }
        val review =
            option?.reviewRevision ?: return option
                ?.prerequisites
                ?.takeIf(List<*>::isNotEmpty)
                ?.let(Result.Companion::failure)
                ?: sdkFailure("sdk.runtime-insights", "The installed SDK did not offer to open this saved trace.")
        val selection =
            mapOf(
                "kind" to TOOL,
                "binding" to observation.required("binding"),
                "observation" to observation,
                "observationSequence" to observation.required("sequence"),
                "profileId" to observation.required("profileId"),
                "settings" to emptyMap<String, String>(),
                "sourceReceipt" to mapOf("receiptId" to receiptId, "digest" to ref.identity),
                "review" to
                    mapOf(
                        "planId" to receiptId,
                        "planRevision" to review,
                        "authorizationRef" to UUID.randomUUID().toString(),
                    ),
            )
        return when (val started = requests.start("runtime.capture", selection)) {
            is Result.Failure -> started
            is Result.Success -> complete(started.value)
        }
    }

    private fun complete(operation: SdkIdeOperation): Result<Uri> {
        val terminal = operation.observe {}
        if (sdkIdeText(terminal, "status") != "ok") return Result.failure(sdkIdeDiagnostics(terminal))
        val result = terminal.required("result")
        require(
            sdkIdeText(result, "toolProfileId") == TOOL && sdkIdeText(result, "operationId") == operation.id &&
                matches(result.required("receipt")),
        ) { "Sarga opened a different trace or tool." }
        val locator = URI(sdkIdeText(result, "nativeUri"))
        require(locator.scheme == "file") { "Sarga did not return a local Insights snapshot." }
        val snapshot = Path.of(locator)
        val captures = scope.root.resolve(".sarga-local/runtime-captures")
        require(
            snapshot.startsWith(captures) && snapshot.parent != captures && snapshot != Path.of(ref.uri) &&
                Files.isRegularFile(snapshot, NOFOLLOW_LINKS) &&
                snapshot.toRealPath() == snapshot,
        ) {
            "Sarga returned an invalid Insights snapshot path."
        }
        require(
            artefactDigest(snapshot) == ref.identity,
        ) { "The native Insights snapshot differs from the reviewed trace." }
        return Result.success(locator)
    }

    private fun matches(receipt: JsonNode): Boolean =
        receipt.isVersionOneCapture() &&
            sdkIdeText(receipt, "receiptId") == receiptId && sdkIdeText(receipt, "digest") == ref.identity &&
            sdkIdeText(receipt, "format") == TRACE_FORMAT && URI(sdkIdeText(receipt, "uri")) == ref.uri &&
            sdkIdeText(receipt, "targetId") == scope.target.sdkTargetId()

    private companion object {
        const val TOOL = "unreal-insights.open"
        const val TRACE_FORMAT = "sarga-unreal-insights"
    }
}
