package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeDeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Path

/** Resolves the selected receipts and obtains the SDK's immutable proposal. */
internal class SdkDeliveryPlanning(
    private val channel: SdkConnection,
) {
    private val saved = SdkSavedReceipts(channel)

    fun channels(target: TargetRef): Result<List<DeliveryChannel>> =
        scoped(target, "distribution channel discovery") { scope, requests ->
            readChannels(scope, target, requests, null)
        }

    fun prepare(request: DeliveryRequest): Result<DeliveryPlan> =
        scoped(request.target, "platform delivery planning") { scope, requests ->
            when (val variant = packageVariant(scope, request)) {
                is Result.Failure -> variant
                is Result.Success -> plan(scope, request, requests, variant.value)
            }
        }

    private fun readChannels(
        scope: SdkBuildScope,
        target: TargetRef,
        requests: SdkIdeRequests,
        variant: String?,
    ): Result<List<DeliveryChannel>> {
        val listed = mutableListOf<DeliveryChannel>()
        val cursors = mutableSetOf<String>()
        val selection =
            buildMap {
                put("targetId", scope.target.sdkTargetId())
                variant?.let { put("variantId", it) }
            }
        var cursor: String? = null
        var revision: String? = null
        do {
            val payload = cursor?.let { selection + ("cursor" to it) } ?: selection
            when (val reply = requests.query("delivery.channels.list", payload)) {
                is Result.Failure -> {
                    val unsupported = reply.diagnostics.all { it.code in unavailableChannelCodes }
                    return if (unsupported) {
                        Result.Failure(reply.diagnostics.map { it.copy(code = "sdk.unsupported") })
                    } else {
                        reply
                    }
                }

                is Result.Success -> {
                    val current = sdkIdeText(reply.value, "revision")
                    require(
                        revision == null || revision == current,
                    ) { "Sarga changed the delivery catalogue during discovery." }
                    revision = current
                    listed +=
                        reply.value.items("items").map {
                            val entry = decodeChannel(scope, target, it)
                            require(variant == null || entry.variantId == null || entry.variantId == variant) {
                                "Sarga returned a channel for a different build variant."
                            }
                            entry
                        }
                    cursor = if (reply.value.hasNonNull("nextCursor")) sdkIdeText(reply.value, "nextCursor") else null
                    require(cursor == null || cursors.add(cursor)) { "Sarga repeated a delivery catalogue cursor." }
                }
            }
        } while (cursor != null)
        require(listed.distinctBy { it.id }.size == listed.size) { "Sarga repeated a delivery channel." }
        return Result.success(listed)
    }

    private fun packageVariant(
        scope: SdkBuildScope,
        request: DeliveryRequest,
    ): Result<String> =
        if (exactPackages(request)) {
            readPackageVariant(scope, request)
        } else {
            sdkFailure("delivery.package-receipt", "Choose exact saved SDK package receipts from this target.")
        }

    private fun exactPackages(request: DeliveryRequest): Boolean =
        request.outputs.isNotEmpty() &&
            request.outputs.distinctBy { it.receiptId }.size == request.outputs.size &&
            request.outputs.all {
                it.target == request.target && it.uri.scheme == "file" &&
                    !it.receiptId.isNullOrBlank()
            }

    private fun readPackageVariant(
        scope: SdkBuildScope,
        request: DeliveryRequest,
    ): Result<String> {
        val variants = mutableSetOf<String?>()
        for (ref in request.outputs) {
            when (val result = saved.open(scope, ref)) {
                is Result.Failure -> return result
                is Result.Success -> variants.add(result.value.metadata["variantId"])
            }
        }
        return variants.singleOrNull()?.let { Result.success(it) }
            ?: sdkFailure("delivery.package-variant", "Choose package receipts from a single SDK build variant.")
    }

    private fun plan(
        scope: SdkBuildScope,
        request: DeliveryRequest,
        requests: SdkIdeRequests,
        variant: String,
    ): Result<DeliveryPlan> =
        when (val listed = readChannels(scope, request.target, requests, variant)) {
            is Result.Failure -> {
                listed
            }

            is Result.Success -> {
                listed.value.singleOrNull { it.id == request.channelId }?.let {
                    requestPlan(scope, request, requests, variant, it)
                } ?: sdkFailure("delivery.channel", "Choose a declared channel for this target and package variant.")
            }
        }

    private fun requestPlan(
        scope: SdkBuildScope,
        request: DeliveryRequest,
        requests: SdkIdeRequests,
        variant: String,
        selected: DeliveryChannel,
    ): Result<DeliveryPlan> {
        val action = request.actionId ?: selected.actions.singleOrNull()
        if (action == null || action !in selected.actions) {
            return if (selected.prerequisites.isNotEmpty()) {
                Result.failure(selected.prerequisites)
            } else {
                sdkFailure("delivery.action", "Choose an advertised action for the delivery channel.")
            }
        }
        val payload =
            mapOf(
                "channelId" to selected.id,
                "channelRevision" to selected.capabilities.revision,
                "actionId" to action,
                "variantId" to variant,
                "packageReceiptIds" to request.outputs.map { checkNotNull(it.receiptId) },
            )
        return when (val reply = requests.query("delivery.plan", payload)) {
            is Result.Failure -> reply
            is Result.Success -> Result.success(decodePlan(scope, request, selected, action, variant, reply.value))
        }
    }

    fun decodePlan(
        scope: SdkBuildScope,
        request: DeliveryRequest,
        selected: DeliveryChannel,
        action: String,
        variant: String,
        row: JsonNode,
    ): DeliveryPlan {
        val reported = decodeChannel(scope, request.target, row.required("channel"))
        require(
            reported == selected && sdkIdeText(row, "actionId") == action && sdkIdeText(row, "variantId") == variant,
        ) {
            "Sarga planned a different delivery channel, action or variant."
        }
        val packages = row.deliveryPackages()
        require(
            packages.size == request.outputs.size &&
                packages.zip(request.outputs).all { (it, ref) ->
                    it.receiptId == ref.receiptId && it.digest == ref.identity && it.format == ref.format
                },
        ) { "Sarga planned a different package selection." }
        val diagnostics = sdkIdeDiagnostics(row, "prerequisites")
        val manifests = row.deliveryManifests(scope.target.sdkTargetId(), packages)
        require(
            diagnostics.any { it.severity.equals("error", ignoreCase = true) } ||
                packages.count { it.format == DELIVERY_MANIFEST_FORMAT } == manifests.size,
        ) { "The selected SDK could not verify the selected delivery manifest." }
        return DeliveryPlan(
            request,
            reported,
            sdkIdeText(row, "planRevision"),
            diagnostics,
            native =
                NativeDeliveryPlan(
                    sdkIdeText(row, "planId"),
                    action,
                    variant,
                    packages,
                    manifests,
                ),
        )
    }

    fun decodeChannel(
        scope: SdkBuildScope,
        target: TargetRef,
        record: JsonNode,
    ): DeliveryChannel {
        val targetId = record.get("targetId")?.takeUnless(JsonNode::isNull)?.let { sdkIdeText(record, "targetId") }
        require(targetId == null || targetId == scope.target.sdkTargetId()) {
            "Sarga returned a channel for a different target."
        }
        val id = sdkIdeText(record, "channelId")
        val provider = sdkIdeText(record, "providerId")
        val actions = record.strings("actions")
        val prerequisites = sdkIdeDiagnostics(record, "prerequisites")
        val destination = record.path("destination").textValue()?.let(::URI)
        require(destination == null || destination.isAbsolute) { "Sarga returned a relative provider destination." }
        if (provider == "local" && destination != null) {
            val path = if (destination.scheme == "file") Path.of(destination) else null
            require(path != null && path != scope.root && path == path.normalize() && path.startsWith(scope.root)) {
                "Sarga returned a local export destination outside the selected workspace."
            }
        }
        val capability =
            CapabilitySet(
                if (actions.isNotEmpty() && prerequisites.isEmpty() &&
                    destination != null
                ) {
                    setOf("review", "submit")
                } else {
                    setOf("review")
                },
                prerequisites.firstOrNull()?.let { mapOf("submit" to it) }.orEmpty(),
                sdkIdeText(record, "channelRevision"),
            )
        return DeliveryChannel(
            id,
            provider,
            id,
            target,
            capability,
            record.strings("formats").toSet(),
            destination,
            actions,
            prerequisites,
            record.path("variantId").textValue(),
            sdkIdeText(record, "requirementsRevision"),
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun <T> scoped(
        target: TargetRef,
        feature: String,
        read: (SdkBuildScope, SdkIdeRequests) -> Result<T>,
    ): Result<T> =
        try {
            val scope = saved.scope(target)
            if (scope == null) {
                channel.unsupported(feature)
            } else {
                read(scope, channel.ideAt(scope.root).projectRequests(scope.target))
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.delivery", failure, "The selected SDK could not $feature.")
        }

    private companion object {
        val unavailableChannelCodes = setOf("OPERATION_UNAVAILABLE", "UNKNOWN_OPERATION")
    }
}

internal fun JsonNode.deliveryPackages(): List<DeliveryPackage> =
    items("packages").map { row ->
        val name = sdkIdeText(row, "artifactName")
        require(name !in setOf(".", "..") && '/' !in name && '\\' !in name) {
            "Sarga returned a nonportable delivery file name."
        }
        DeliveryPackage(sdkIdeText(row, "receiptId"), sdkIdeText(row, "digest"), sdkIdeText(row, "format"), name)
    }
