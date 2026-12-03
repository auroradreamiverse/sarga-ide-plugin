package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSourceEvidence
import com.fasterxml.jackson.databind.JsonNode

internal fun sdkSourceEvidence(
    record: JsonNode,
    authoredField: String,
): DebugSourceEvidence {
    val authored = record.path(authoredField)
    return DebugSourceEvidence(
        sdkIdeText(record, "unitId"),
        sdkIdeText(record, "nativeInputId"),
        record.path("generatedDigest").textValue(),
        record.path("firstLine").takeIf(JsonNode::isInt)?.intValue(),
        record.path("lastLine").takeIf(JsonNode::isInt)?.intValue(),
        authored.path("file").textValue(),
        authored.path("line").takeIf(JsonNode::isInt)?.intValue(),
        authored.path("column").takeIf(JsonNode::isInt)?.intValue(),
    )
}
