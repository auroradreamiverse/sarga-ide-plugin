package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionValue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import com.fasterxml.jackson.databind.JsonNode

internal val runtimeTraceTopics = setOf("boundary", "process", "source")
internal const val RUNTIME_TRACE_FORMAT = "sarga-runtime-trace"
private val unrealDesktopDestinations = setOf("desktop-standalone", "desktop-editor-play", "desktop-packaged")

/** Reads native checkpoint values with the scope provided by the SDK. */
internal class SdkRuntimeObservation(
    private val selected: SdkRunBinding,
    private val requests: SdkIdeRequests = selected.requests,
) {
    fun read(query: InspectionQuery): Result<RuntimeObservation> {
        val topics = query.topics.ifEmpty { runtimeTraceTopics }
        if (!(runtimeTraceTopics + runtimeGameTopics).containsAll(topics)) {
            return sdkFailure(
                "sdk.runtime-topic",
                "Choose a supported runtime observation topic.",
            )
        }
        return when (val verified = verifySavedReceipt(query)) {
            is Result.Failure -> verified
            is Result.Success -> inspect(query, topics)
        }
    }

    private fun inspect(
        query: InspectionQuery,
        topics: Set<String>,
    ): Result<RuntimeObservation> {
        val payload =
            buildMap {
                put("binding", selected.binding())
                put("topics", topics.sorted())
                query.observedAt?.let { put("observationSequence", it) }
                query.entity?.let { put("entityId", it) }
                query.recordedReceiptId?.let { put("recordedReceiptId", it) }
                query.captureFrame?.let { put("captureFrame", it) }
            }
        return when (val response = requests.query("runtime.inspect", payload)) {
            is Result.Failure -> response
            is Result.Success -> Result.success(decode(query, topics, response.value))
        }
    }

    private fun verifySavedReceipt(query: InspectionQuery): Result<Unit> {
        val digest = query.recordedReceiptDigest ?: return Result.success(Unit)
        val receiptId = query.recordedReceiptId?.takeIf(String::isNotBlank)
        return if (receiptId == null) {
            sdkFailure("sdk.runtime-receipt", "Choose a saved runtime receipt for the selected digest.")
        } else {
            when (
                val opened =
                    requests.query(
                        "receipts.open",
                        mapOf("receiptId" to receiptId, "expectedDigest" to digest),
                    )
            ) {
                is Result.Failure -> {
                    opened
                }

                is Result.Success -> {
                    val receipt = opened.value.required("receipt")
                    val current = sdkIdeText(opened.value, "availability") == "current"
                    val matches =
                        sdkIdeText(receipt, "receiptId") == receiptId && sdkIdeText(receipt, "digest") == digest &&
                            sdkIdeText(receipt, "targetId") == selected.scope.target.sdkTargetId()
                    require(current && matches) { "Sarga opened a different saved runtime receipt." }
                    Result.success(Unit)
                }
            }
        }
    }

    fun decode(
        query: InspectionQuery,
        topics: Set<String>,
        native: JsonNode,
    ): RuntimeObservation {
        selected.requireBinding(native)
        val mode = sdkIdeText(native, "mode")
        val sequence = native.required("sequence")
        val settings = native.settings("effectiveSettings")
        val profile = sdkIdeText(native, "profileId")
        require(
            mode == (if (query.recordedReceiptId == null) "live" else "recorded") &&
                sequence.isIntegralNumber && sequence.canConvertToLong() && sequence.longValue() > 0 &&
                (query.observedAt == null || sequence.longValue() == query.observedAt) &&
                native.strings("topics").toSet() == topics && settings["buildDigest"] == query.run.build.identity &&
                settings["destinationId"] == query.run.destinationId && settings["profileId"] == profile,
        ) { "Sarga returned a different runtime observation." }
        val revision = sdkIdeText(native, "revision")
        val sequenceNumber = sequence.longValue()
        val options = SdkRuntimeRecords.options(native, query.captureFrame)
        val captureReviews = captureReviews(native, mode, sequenceNumber, profile, revision, options)
        val available = if (native.has("availableTopics")) native.strings("availableTopics").toSet() else topics
        return RuntimeObservation(
            query.run,
            selected.world,
            mode,
            sequenceNumber,
            native.inspectionValues(),
            query.entity,
            settings,
            revision,
            profile,
            native.items("sourceLinks").map { sdkSourceEvidence(it, "source") },
            captureReviews?.keys?.toList() ?: captureKinds(query, mode, settings),
            native.path("availability").textValue(),
            captureReviews,
            available,
            SdkRuntimeRecords.game(query.copy(topics = topics), native),
            options,
        )
    }

    private fun captureReviews(
        native: JsonNode,
        mode: String,
        sequence: Long,
        profile: String,
        revision: String,
        options: List<RuntimeCaptureOption>,
    ): Map<String, String>? {
        if (mode != "live" || !native.has("captureOptions")) return null
        val reference = native.required("observation")
        selected.requireBinding(reference)
        val ordinal = reference.required("sequence")
        require(
            sdkIdeText(reference, "ownerGeneration") == selected.review.hostGeneration &&
                sdkIdeText(reference, "profileId") == profile &&
                sdkIdeText(reference, "revision") == revision &&
                ordinal.isIntegralNumber && ordinal.canConvertToLong() && ordinal.longValue() == sequence,
        ) { "Sarga reviewed a different runtime checkpoint or owner." }
        return options.mapNotNull { option -> option.reviewRevision?.let { option.id to it } }.toMap()
    }

    private fun captureKinds(
        query: InspectionQuery,
        mode: String,
        settings: Map<String, String>,
    ): List<String> {
        if (mode != "live" || query.entity != null) return emptyList()
        val destination = query.run.nativeBinding?.destinationId
        val traceChannels = settings["unrealTraceChannels"].orEmpty().split(',').filter(String::isNotBlank)
        return buildList {
            add("trace")
            if (destination in unrealDesktopDestinations) {
                add("unreal-log")
                if (traceChannels.isNotEmpty()) add("unreal-insights")
                if ("screenshot" in traceChannels) add("unreal-frame")
            }
        }
    }

    private fun JsonNode.inspectionValues(): List<InspectionValue> {
        val values = required("values")
        require(values.isObject) { "Sarga returned invalid runtime values." }
        return values.properties().map { (name, value) ->
            require(value.isTextual || value.isIntegralNumber) { "Sarga returned an unsupported checkpoint value." }
            InspectionValue(name, if (value.isTextual) "string" else "integer", value.asText(), null)
        }
    }
}

internal fun SdkRunBinding.requireBinding(record: JsonNode) {
    require(record.required("binding") == sdkIdeJson.valueToTree<JsonNode>(binding())) {
        "Sarga returned runtime evidence for a different build, process or role."
    }
}

internal fun JsonNode.settings(field: String): Map<String, String> {
    val values = required(field)
    require(values.isObject && values.all(JsonNode::isTextual)) { "Sarga returned invalid runtime settings." }
    return values.properties().associate { it.key to it.value.textValue() }
}
