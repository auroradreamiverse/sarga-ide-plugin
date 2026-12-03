package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditActionAvailability
import com.fasterxml.jackson.databind.JsonNode

/** Checks that every availability result belongs to this request before exposing it to the editors. */
internal class SdkCapabilityPage(
    private val scope: Map<String, String>,
    private val requested: Set<String>,
) {
    fun decode(page: JsonNode): CapabilitySet {
        val revision = sdkIdeText(page, "revision")
        val items = page.items("items")
        val records = items.associateBy { sdkIdeText(it, "operationId") }
        require(records.keys == requested && records.size == items.size()) {
            "Sarga returned incomplete or unrelated operation availability."
        }
        val available = mutableSetOf<String>()
        val unavailable = mutableMapOf<String, Diagnostic>()
        for ((operation, record) in records) {
            checkScope(record, revision)
            when (sdkIdeText(record, "state")) {
                "supported" -> {
                    available.add(operation)
                }

                "unsupported", "missingPrerequisites" -> {
                    unavailable[operation] =
                        sdkIdeDiagnostics(record, "prerequisites").firstOrNull()
                            ?: sdkDiagnostic("sdk.unsupported", "The selected Sarga SDK did not enable $operation.")
                }

                else -> {
                    error("Sarga returned an unknown availability state for $operation.")
                }
            }
        }
        val actions = records["editor.edits.preview"]?.get("features")?.get("actions")?.let { values ->
            require(values.isArray)
            values.map { action ->
                val state = sdkIdeText(action, "state")
                require(state in setOf("supported", "unsupported", "missingPrerequisites"))
                EditActionAvailability(sdkIdeText(action, "kind"), state, sdkIdeDiagnostics(action, "prerequisites"))
            }.also { require(it.map(EditActionAvailability::kind).distinct().size == it.size) }
        }.orEmpty()
        return CapabilitySet(available, unavailable, revision, actions)
    }

    private fun checkScope(
        record: JsonNode,
        revision: String,
    ) {
        val version = record.required("contractVersion")
        val effective = record.required("effectiveScope")
        require(
            version.isInt && version.intValue() == SDK_IDE_SCHEMA &&
                sdkIdeText(effective, "revision") == revision &&
                scope.all { (key, value) -> effective.path(key).textValue() == value },
        ) {
            "Sarga returned availability for an incompatible contract or a different selection."
        }
    }
}
