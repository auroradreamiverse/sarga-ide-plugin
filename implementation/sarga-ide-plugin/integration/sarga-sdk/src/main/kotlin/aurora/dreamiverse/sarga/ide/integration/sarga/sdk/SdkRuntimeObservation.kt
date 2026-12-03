package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeGameRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionValue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservationRef
import com.fasterxml.jackson.databind.JsonNode

internal val runtimeTraceTopics = setOf("boundary", "process", "source")
private val gameTopics = setOf("world", "entity", "visual", "gameplay", "replication")
internal const val RUNTIME_TRACE_FORMAT = "sarga-runtime-trace"
private val unrealDesktopDestinations = setOf("desktop-standalone", "desktop-editor-play", "desktop-packaged")

/** Reads native checkpoint values with the scope provided by the SDK. */
internal class SdkRuntimeObservation(
    private val selected: SdkRunBinding,
    private val requests: SdkIdeRequests = selected.requests,
) {
    fun read(query: InspectionQuery): Result<RuntimeObservation> {
        val topics = query.topics.ifEmpty { runtimeTraceTopics }
        if (!(runtimeTraceTopics + gameTopics).containsAll(topics)) {
            return sdkFailure(
                "sdk.runtime-topic",
                "Choose topics reported by the selected runtime.",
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
        val reference = native.get("observation")?.let { reference ->
            selected.requireBinding(reference)
            val owner = sdkIdeText(reference, "ownerGeneration")
            require((query.recordedReceiptId != null || owner == selected.review.hostGeneration) &&
                reference.required("sequence") == sequence && sdkIdeText(reference, "revision") == revision &&
                sdkIdeText(reference, "profileId") == profile
            ) { "Sarga returned a reference for a different runtime checkpoint or owner." }
            RuntimeObservationRef(owner, selected.binding(), sequence.longValue(), profile, revision)
        }
        val availability = native.path("availability").textValue()
        require(availability == null || availability in setOf("live", "retained", "saved") &&
            (availability == "saved") == (query.recordedReceiptId != null)) { "Sarga returned an invalid observation availability." }
        val captureReviews = native.get("captureOptions")?.let { choices ->
            require(choices.isArray && reference != null) { "Sarga returned unbound capture choices." }
            val supported = choices.filter { sdkIdeText(it, "state") == "supported" }
            require(supported.size == supported.map { sdkIdeText(it, "id") }.distinct().size)
            supported.associate { sdkIdeText(it, "id") to sdkIdeText(it, "reviewRevision") }
        }
        return RuntimeObservation(
            query.run,
            selected.world,
            mode,
            sequence.longValue(),
            native.inspectionValues(),
            query.entity,
            settings,
            revision,
            profile,
            native.items("sourceLinks").map { sdkSourceEvidence(it, "source") },
            captureReviews?.keys?.toList() ?: captureKinds(query, mode, settings),
            reference, availability, captureReviews.orEmpty(),
            native.get("availableTopics")?.let { native.strings("availableTopics").toSet() } ?: runtimeTraceTopics,
            native.get("gameRecords")?.map { record ->
                val topic = sdkIdeText(record, "topic")
                require(topic in topics && topic in gameTopics)
                val ordinal = record.required("ordinal")
                require(ordinal.isIntegralNumber && ordinal.canConvertToLong() && ordinal.longValue() >= 0)
                RuntimeGameRecord(topic, ordinal.longValue(), record.path("entityId").textValue(),
                    record.settings("values"), record.path("source").path("file").textValue())
            }.orEmpty(),
        )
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
