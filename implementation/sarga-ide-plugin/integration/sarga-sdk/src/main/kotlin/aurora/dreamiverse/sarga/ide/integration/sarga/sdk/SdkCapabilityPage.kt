package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublishedGameTarget
import com.fasterxml.jackson.databind.JsonNode

/** Checks that every availability result belongs to this request before exposing it to the editors. */
internal class SdkCapabilityPage(
    private val scope: Map<String, String>,
    private val requested: Set<String>,
) {
    fun decode(pages: List<JsonNode>): SdkCapabilitySnapshot {
        val revision = sdkIdeText(pages.first(), "revision")
        val facts = projectFacts(pages)
        val available = mutableSetOf<String>()
        val unavailable = mutableMapOf<String, Diagnostic>()
        val operations = mutableSetOf<String>()
        for (page in pages) {
            require(sdkIdeText(page, "revision") == revision) { "Sarga changed capability revision across pages." }
            for (record in page.items("items")) {
                val operation = sdkIdeText(record, "operationId")
                require(operations.add(operation)) { "Sarga repeated operation availability for $operation." }
                checkScope(record, revision)
                val missing = missingPrerequisite(operation, record)
                if (missing == null) available += operation else unavailable[operation] = missing
                if (missing == null && operation == EDIT) readEditActions(record, available, unavailable)
            }
        }
        require(requested.isEmpty() || operations == requested) {
            "Sarga returned incomplete or unrelated operation availability."
        }
        val game =
            facts?.get("gameTarget")?.let { record ->
                require(sdkIdeText(record, "targetId") == scope["targetId"]) {
                    "Sarga returned facts for a different game target."
                }
                sdkPublishedGameTarget(record)
            }
        return SdkCapabilitySnapshot(CapabilitySet(available, unavailable, revision, game), facts)
    }

    private fun readEditActions(
        record: JsonNode,
        available: MutableSet<String>,
        unavailable: MutableMap<String, Diagnostic>,
    ) {
        val actions = record.path("features").path("actions")
        if (actions.isMissingNode) return
        require(actions.isArray) { "Sarga returned invalid editor action capability records." }
        for (action in actions) {
            val key = "$EDIT.${sdkIdeText(action, "kind")}"
            require(key !in available && key !in unavailable) { "Sarga repeated availability for $key." }
            val missing = missingPrerequisite(key, action)
            if (missing == null) available += key else unavailable[key] = missing
        }
    }

    private fun missingPrerequisite(
        operation: String,
        record: JsonNode,
    ): Diagnostic? =
        when (sdkIdeText(record, "state")) {
            "supported" -> {
                null
            }

            "unsupported", "missingPrerequisites" -> {
                sdkIdeDiagnostics(record, "prerequisites").firstOrNull()
                    ?: sdkDiagnostic("sdk.unsupported", "The selected Sarga SDK did not enable $operation.")
            }

            else -> {
                error("Sarga returned an unknown availability state for $operation.")
            }
        }

    private fun projectFacts(pages: List<JsonNode>): JsonNode? {
        val reported = pages.mapNotNull { it.get("projectFacts") }.distinct()
        val facts = reported.singleOrNull()
        require(facts != null || reported.isEmpty()) { "Sarga changed project facts across capability pages." }
        if (facts == null) return null
        val fields = listOf("graphRevision", "moduleId", "targetId")
        require(fields.all { sdkIdeText(facts, it) == scope[it] }) {
            "Sarga returned project facts for a different selection."
        }
        return facts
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

    private companion object {
        const val EDIT = "editor.edits.preview"
    }
}

internal data class SdkCapabilitySnapshot(
    val capabilities: CapabilitySet,
    val projectFacts: JsonNode?,
)

internal fun sdkGameTarget(record: JsonNode): GameTarget =
    GameTarget(
        sdkIdeText(record, "targetId"),
        sdkIdeText(record, "role"),
        sdkIdeText(record, "platform"),
        sdkIdeText(record, "abi"),
        sdkIdeText(record, "toolProfileId"),
        sdkIdeText(record, "toolProfileRevision"),
    )

internal fun sdkPublishedGameTarget(record: JsonNode): PublishedGameTarget =
    PublishedGameTarget(
        sdkIdeText(record, "engine"),
        sdkIdeText(record, "engineBaseline"),
        sdkGameTarget(record),
    )
