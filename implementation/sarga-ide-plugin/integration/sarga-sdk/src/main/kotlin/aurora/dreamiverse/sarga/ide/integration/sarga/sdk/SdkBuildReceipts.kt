package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildReceiptEvidence
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildReport
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Retains the verified receipts already published by the build, including on failure. */
internal class SdkBuildReceipts(
    private val channel: SdkConnection,
    private val request: BuildRequest,
    private val scope: SdkBuildScope,
    private val producer: String,
    private val nativeId: String,
) {
    private val recorded = linkedMapOf<String, Receipt>()
    val outputs: List<ArtefactRef> get() = recorded.values.map { it.ref }

    fun record(event: JsonNode): List<ArtefactRef> {
        val items = event.required("receipts")
        require(items.isArray) { "Sarga returned an invalid build receipt list." }
        val batch = items.map(::decode)
        val pending = linkedMapOf<String, Receipt>()
        for (receipt in batch) {
            val id = requireNotNull(receipt.ref.receiptId)
            val previous = recorded[id] ?: pending[id]
            require(previous == null || previous == receipt) { "Sarga changed an already published build receipt." }
            if (previous == null) {
                verify(receipt.ref)
                pending[id] = receipt
            }
        }
        recorded.putAll(pending)
        pending.values.forEach { channel.artefacts.record(it.ref) }
        return batch.map { it.ref }
    }

    fun stages(build: JsonNode): List<JsonNode> {
        require(sdkIdeText(build, "operationId") == nativeId) { "Sarga returned a result for another build." }
        val stages = build.sdkRecords("stages").toList()
        require(stages.map { sdkIdeText(it, "stageId") }.distinct().size == stages.size) {
            "Sarga returned duplicate build stages."
        }
        return stages
    }

    fun result(
        build: JsonNode,
        diagnostics: List<Diagnostic>,
    ): BuildOutput {
        val primary =
            build.get("primaryLaunchReceipt")?.takeUnless(JsonNode::isNull)?.let(::launchReceipt)
                ?: outputs.singleOrNull()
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

    private fun verify(ref: ArtefactRef) {
        if (ref.buildEvidence?.directory == true) {
            val result = SdkSavedReceipts(channel).open(scope, ref)
            require(result is Result.Success) { "The SDK could not verify the native build directory receipt." }
        } else {
            require(
                artefactDigest(Path.of(ref.uri)) == ref.identity,
            ) { "The build output differs from its SDK receipt." }
        }
    }

    private fun decode(node: JsonNode): Receipt {
        val target = request.target
        require(
            sdkIdeText(node, "operationId") == nativeId && sdkIdeText(node, "targetId") == scope.target.sdkTargetId() &&
                sdkIdeText(node, "variantId") == request.variant && sdkIdeText(node, "profileId") == request.profile,
        ) { "Sarga returned a receipt for a different build selection." }
        val uri = URI(sdkIdeText(node, "uri"))
        val path = Path.of(uri).toRealPath()
        val owned = path == Path.of(uri) && path.startsWith(scope.root) && path != scope.root
        val directoryFlags = listOfNotNull(node.get("directory"), node.path("workflow").get("directory"))
        require(directoryFlags.all(JsonNode::isBoolean)) { "Sarga returned an invalid build output directory flag." }
        val directory = directoryFlags.any(JsonNode::booleanValue)
        val materialized = if (directory) Files.isDirectory(path) else Files.isRegularFile(path)
        require(owned && materialized) { "The build receipt must identify an output in its Sarga project." }
        val digest = sdkIdeText(node, "digest")
        require(digest.matches(sha256)) { "Sarga returned an invalid build receipt digest." }
        val production = sdkIdeText(node, "producedOrReused")
        require(production == "produced" || production == "reused") {
            "Sarga returned an invalid build receipt production state."
        }
        val evidence =
            request.declaredAction?.native?.let { native ->
                val report =
                    if (directory) {
                        null
                    } else {
                        SdkNativeBuildReport(
                            scope.root,
                            native.engineBaseline,
                        ).read(path, digest)
                    }
                node.buildReceiptEvidence(directory, report)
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
                node.launchArtefact(),
                evidence,
            )
        return Receipt(ref, production == "reused")
    }

    private fun JsonNode.buildReceiptEvidence(
        directory: Boolean,
        report: NativeBuildReport?,
    ): BuildReceiptEvidence {
        val version = required("formatVersion")
        require(version.isInt && version.intValue() > 0) { "Sarga returned an invalid build output version." }
        val stage = sdkIdeText(this, "stageId")
        val toolchain = sdkIdeText(this, "toolchainId")
        require(toolchain == request.declaredAction?.toolchain) { "Sarga returned a different build toolchain." }
        return BuildReceiptEvidence(
            stage,
            toolchain,
            version.intValue(),
            strings("sourceRefs").map(::URI),
            strings("dependencyReceiptIds"),
            directory,
            report,
        )
    }

    private data class Receipt(
        val ref: ArtefactRef,
        val reused: Boolean,
    )

    private companion object {
        private val sha256 = Regex("[0-9a-f]{64}")
    }
}

/** Projects a launch record only when it belongs to its containing SDK receipt. */
internal fun JsonNode.launchArtefact(): LaunchArtefact? =
    get("launch")?.takeUnless(JsonNode::isNull)?.let { launch ->
        require(
            listOf("receiptId", "digest", "format", "variantId").all {
                sdkIdeText(launch, it) == sdkIdeText(this, it)
            },
        ) { "Sarga returned an unrelated archive launch record." }
        LaunchArtefact(
            entries = launch.strings("entryIds"),
            roles = launch.strings("roleIds"),
            variant = sdkIdeText(launch, "variantId"),
            profile = sdkIdeText(this, "profileId"),
            buildFingerprint = sdkIdeText(launch, "buildFingerprint"),
            platform = sdkIdeText(launch, "platform"),
            architecture = sdkIdeText(launch, "abi"),
            destinationKinds = launch.strings("destinationClasses"),
        )
    }
