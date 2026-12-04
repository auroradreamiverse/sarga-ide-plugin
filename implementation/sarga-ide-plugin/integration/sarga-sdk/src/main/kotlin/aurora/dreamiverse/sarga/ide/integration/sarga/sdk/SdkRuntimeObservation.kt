package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionValue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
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
        if (!runtimeTraceTopics.containsAll(topics)) {
            return sdkFailure(
                "sdk.runtime-topic",
                "The installed runtime reports boundary, process and generated source checkpoints.",
            )
        }
        val payload =
            buildMap {
                put("binding", selected.binding())
                put("topics", topics.sorted())
                query.observedAt?.let { put("observationSequence", it) }
                query.entity?.let { put("entityId", it) }
                query.recordedReceiptId?.let { put("recordedReceiptId", it) }
            }
        return when (val response = requests.query("runtime.inspect", payload)) {
            is Result.Failure -> response
            is Result.Success -> Result.success(decode(query, topics, response.value))
        }
    }

    private fun decode(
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
        val captureReviews = captureReviews(native, mode, sequenceNumber, profile, revision)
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
        )
    }

    private fun captureReviews(
        native: JsonNode,
        mode: String,
        sequence: Long,
        profile: String,
        revision: String,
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
        return native
            .items("captureOptions")
            .filter { it.path("state").textValue() == "supported" }
            .associate { option ->
                require(option.path("version").asInt() == 1) { "Sarga returned an unsupported capture option version." }
                sdkIdeText(option, "id") to sdkIdeText(option, "reviewRevision")
            }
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
