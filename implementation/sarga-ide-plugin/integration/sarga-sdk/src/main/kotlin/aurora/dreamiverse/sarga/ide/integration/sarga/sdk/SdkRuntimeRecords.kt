package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DiagnosticLocation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeGameRecord
import com.fasterxml.jackson.databind.JsonNode

internal val runtimeGameTopics = setOf("world", "entity", "visual", "gameplay", "replication")

/** Decodes the SDK's separate game facts and capture choices, preserving their scope. */
internal object SdkRuntimeRecords {
    fun game(
        query: InspectionQuery,
        observation: JsonNode,
    ): List<RuntimeGameRecord> {
        if (!observation.has("gameRecords")) return emptyList()
        val records =
            observation.items("gameRecords").map { record ->
                val topic = sdkIdeText(record, "topic")
                val ordinal = checkNotNull(record.nonnegativeLong("ordinal"))
                val entity = record.get("entityId")?.let { sdkIdeText(record, "entityId") }
                val values = record.settings("values")
                val selected =
                    topic in runtimeGameTopics && topic in query.topics &&
                        (query.entity == null || query.entity == entity)
                require(
                    selected && entity?.isBlank() != true && values.isNotEmpty(),
                ) { "Sarga returned a different runtime record." }
                val source =
                    record.get("source")?.let {
                        DiagnosticLocation(
                            sdkIdeText(it, "file"),
                            it.path("line").takeIf(JsonNode::isInt)?.intValue(),
                            it.path("column").takeIf(JsonNode::isInt)?.intValue(),
                        )
                    }
                RuntimeGameRecord(topic, ordinal, entity, values, source)
            }
        require(records.zipWithNext().all { (before, after) -> before.ordinal < after.ordinal }) {
            "The native runtime record order did not advance."
        }
        return records
    }

    fun options(
        observation: JsonNode,
        frame: Long?,
    ): List<RuntimeCaptureOption> {
        if (!observation.has("captureOptions")) return emptyList()
        val choices =
            observation.items("captureOptions").map { option ->
                val state = sdkIdeText(option, "state")
                val mode = sdkIdeText(option, "selectionMode")
                val revision = option.get("reviewRevision")?.textValue()
                val selected = option.nonnegativeLong("frame")
                val id = sdkIdeText(option, "id")
                val version = option.path("version")
                require(
                    version.isInt && version.intValue() == 1 && mode in setOf("live", "retained") &&
                        state in setOf("supported", "missingPrerequisites", "unsupported"),
                ) { "Sarga returned an unsupported capture option." }
                require(
                    (revision?.isNotBlank() == true) == (state == "supported") &&
                        (if (id == "unreal-frame") selected == frame else selected == null),
                ) { "Sarga reviewed a different capture or frame." }
                RuntimeCaptureOption(
                    id,
                    sdkIdeText(option, "format"),
                    mode,
                    state,
                    revision,
                    sdkIdeDiagnostics(option, "prerequisites"),
                    selected,
                )
            }
        require(
            choices.distinctBy(RuntimeCaptureOption::id).size == choices.size,
        ) { "Sarga repeated a capture option." }
        return choices
    }
}

internal fun JsonNode.isVersionOneCapture(): Boolean = path("formatVersion").takeIf(JsonNode::isInt)?.intValue() == 1

internal fun JsonNode.nonnegativeLong(field: String): Long? =
    get(field)?.let { number ->
        require(number.isIntegralNumber && number.canConvertToLong() && number.longValue() >= 0) {
            "Sarga returned an invalid $field."
        }
        number.longValue()
    }
