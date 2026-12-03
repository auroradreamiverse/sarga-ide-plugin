package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Retains the verified receipts already published by the build, including on failure. */
internal class SdkBuildReceipts(
    private val channel: SdkConnection,
    private val request: BuildRequest,
    private val producer: String,
    private val nativeId: String,
) {
    private val root = Path.of(channel.workspace.root).toRealPath()
    private val recorded = linkedMapOf<String, Receipt>()
    val outputs: List<ArtefactRef> get() = recorded.values.map { it.ref }

    fun record(event: JsonNode): List<ArtefactRef> {
        val items = event.required("receipts")
        require(items.isArray) { "Sarga returned an invalid build receipt list." }
        return items.map { node ->
            val receipt = decode(node)
            val id = requireNotNull(receipt.ref.receiptId)
            val previous = recorded.putIfAbsent(id, receipt)
            require(previous == null || previous == receipt) { "Sarga changed an already published build receipt." }
            if (previous == null) channel.artefacts.record(receipt.ref)
            receipt.ref
        }
    }

    fun result(
        build: JsonNode,
        diagnostics: List<Diagnostic>,
    ): BuildOutput {
        require(sdkIdeText(build, "operationId") == nativeId) { "Sarga returned a result for another build." }
        val stages = build.required("stages")
        require(stages.isArray) { "Sarga returned an invalid list of build stages." }
        stages.forEach { record(it) }
        val primary = build.get("primaryLaunchReceipt")?.let(::launchReceipt) ?: outputs.singleOrNull()
        val reused = recorded.isNotEmpty() && recorded.values.all { it.reused }
        return BuildOutput(request, primary, outputs, reused, diagnostics)
    }

    private fun launchReceipt(node: JsonNode): ArtefactRef {
        val id = sdkIdeText(node, "receiptId")
        val ref = requireNotNull(recorded[id]?.ref) { "Sarga selected a launch output without a build receipt." }
        require(ref.identity == sdkIdeText(node, "digest") && ref.format == sdkIdeText(node, "format")) {
            "The launch output does not match the published build receipt."
        }
        return ref
    }

    private fun decode(node: JsonNode): Receipt {
        val target = request.target
        val targetId =
            if (target.target.startsWith(
                    ':',
                )
            ) {
                target.target
            } else {
                "${target.module.trimEnd(':')}:${target.target}"
            }
        require(
            sdkIdeText(node, "operationId") == nativeId && sdkIdeText(node, "targetId") == targetId &&
                sdkIdeText(node, "variantId") == request.variant && sdkIdeText(node, "profileId") == request.profile,
        ) { "Sarga returned a receipt for a different build selection." }
        val uri = URI(sdkIdeText(node, "uri"))
        val path = Path.of(uri).toRealPath()
        require(path.startsWith(root) && Files.isRegularFile(path)) {
            "The build receipt must identify a file in the workspace."
        }
        val digest = sdkIdeText(node, "digest")
        require(digest.matches(sha256)) { "Sarga returned an invalid build receipt digest." }
        val production = sdkIdeText(node, "producedOrReused")
        require(production == "produced" || production == "reused") {
            "Sarga returned an invalid build receipt production state."
        }
        val ref =
            ArtefactRef(
                uri,
                sdkIdeText(node, "format"),
                digest,
                target,
                producer,
                null,
                sdkIdeText(node, "receiptId"),
                nativeId,
            )
        return Receipt(ref, production == "reused")
    }

    private data class Receipt(
        val ref: ArtefactRef,
        val reused: Boolean,
    )

    private companion object {
        val sha256 = Regex("[0-9a-f]{64}")
    }
}
