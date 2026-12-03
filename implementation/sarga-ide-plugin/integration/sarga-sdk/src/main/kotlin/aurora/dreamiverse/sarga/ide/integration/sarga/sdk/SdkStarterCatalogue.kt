package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import com.fasterxml.jackson.databind.JsonNode

internal class SdkStarterCatalogue {
    fun list(
        requests: SdkIdeRequests,
        query: ScaffoldStarterQuery,
    ): Result<List<ScaffoldStarter>> {
        val starters = mutableListOf<ScaffoldStarter>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val payload = mapOf("dialect" to query.dialect.id) + listOfNotNull(cursor?.let { "cursor" to it })
            when (val page = requests.query("project.starters.list", payload)) {
                is Result.Failure -> {
                    return page
                }

                is Result.Success -> {
                    starters += page.value.items("items").flatMap { decode(it, query.kind, query.dialect.id) }
                    cursor = page.value.path("nextCursor").textValue()
                    require(cursor == null || cursors.add(cursor)) { "Sarga repeated a starter catalogue cursor." }
                }
            }
        } while (cursor != null)
        return Result.success(starters)
    }

    private fun decode(
        starter: JsonNode,
        kind: String,
        dialect: String,
    ): List<ScaffoldStarter> {
        if (dialect !in starter.strings("dialects")) return emptyList()
        val id = sdkIdeText(starter, "id")
        val revision = starter.path("revision")
        require(
            revision.isIntegralNumber && revision.canConvertToLong(),
        ) { "Sarga returned an invalid starter revision." }
        val toolchains = starter.items("toolchains").map { sdkIdeText(it, "id") }
        return starter.items("selections").filter { sdkIdeText(it, "kind") == kind }.flatMap { selection ->
            val prerequisites =
                sdkIdeDiagnostics(starter, "prerequisites") + sdkIdeDiagnostics(selection, "prerequisites")
            val parents = selection.strings("parentModuleIds")
            val targets = selection.strings("targetIds")
            toolchains.flatMap { toolchain ->
                selection.strings("wrapperModes").map { wrapper ->
                    ScaffoldStarter(id, revision.longValue(), toolchain, wrapper, parents, targets, prerequisites)
                }
            }
        }
    }
}

internal fun JsonNode.items(field: String): JsonNode =
    required(field).also { require(it.isArray) { "Sarga did not return a valid $field list." } }

internal fun JsonNode.strings(field: String): List<String> =
    items(field).map { checkNotNull(it.textValue()) { "Sarga returned a non-text value in $field." } }
