package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldToolchain
import com.fasterxml.jackson.databind.JsonNode

/** Reads starter choices from the active SDK and checks them again before asking it to plan. */
internal class SdkStarterCatalogue {
    fun list(
        requests: SdkIdeRequests,
        query: ScaffoldStarterQuery,
    ): Result<List<ScaffoldStarter>> {
        val starters = linkedSetOf<ScaffoldStarter>()
        val cursors = mutableSetOf<String>()
        val filter = query.targetIds?.takeIf { it.isNotEmpty() }
        var revision: String? = null
        var cursor: String? = null
        do {
            val payload =
                buildMap {
                    put("dialect", query.dialect.id)
                    filter?.let { put("targetIds", it) }
                    cursor?.let { put("cursor", it) }
                }
            when (val page = requests.query("project.starters.list", payload)) {
                is Result.Failure -> {
                    return page
                }

                is Result.Success -> {
                    val current = sdkIdeText(page.value, "revision")
                    require(
                        revision == null || revision == current,
                    ) { "Sarga changed the starter catalogue while reading it." }
                    revision = current
                    page.value.items("items").flatMap { decode(it, query, current, filter) }.forEach { starter ->
                        require(starters.add(starter)) { "Sarga returned a duplicate starter choice." }
                    }
                    cursor = page.value.path("nextCursor").textValue()
                    require(cursor == null || cursors.add(cursor)) { "Sarga repeated a starter catalogue cursor." }
                }
            }
        } while (cursor != null)
        return Result.success(starters.toList())
    }

    fun available(
        requests: SdkIdeRequests,
        query: ScaffoldStarterQuery,
        selected: ScaffoldStarter,
    ): Result<Unit> =
        when (val listed = list(requests, query.copy(targetIds = selected.targetFilter))) {
            is Result.Failure -> {
                listed
            }

            is Result.Success -> {
                val current = listed.value.singleOrNull { candidate -> matches(candidate, selected) }
                when {
                    current == null -> {
                        sdkFailure(
                            "sdk.starter-stale",
                            "Choose a starter from the current SDK catalogue.",
                        )
                    }

                    current.prerequisites.isNotEmpty() -> {
                        Result.failure(current.prerequisites)
                    }

                    else -> {
                        Result.success(Unit)
                    }
                }
            }
        }

    private fun matches(
        current: ScaffoldStarter,
        selected: ScaffoldStarter,
    ): Boolean =
        current.copy(
            prerequisites = selected.prerequisites,
            catalogueRevision = current.catalogueRevision.takeIf { selected.catalogueRevision != null },
            toolchain = current.toolchain.takeIf { selected.toolchain != null },
        ) == selected

    private fun decode(
        starter: JsonNode,
        query: ScaffoldStarterQuery,
        catalogueRevision: String,
        targetFilter: List<String>?,
    ): List<ScaffoldStarter> {
        if (query.dialect.id !in starter.strings("dialects")) return emptyList()
        val id = sdkIdeText(starter, "id")
        val revision = starter.required("revision")
        require(revision.isIntegralNumber && revision.canConvertToLong() && revision.longValue() > 0) {
            "Sarga returned an invalid starter revision."
        }
        val toolchains = starter.items("toolchains")
        return starter.items("selections").filter { sdkIdeText(it, "kind") == query.kind }.flatMap { selection ->
            val prerequisites =
                sdkIdeDiagnostics(starter, "prerequisites") + sdkIdeDiagnostics(selection, "prerequisites")
            val parents = selection.strings("parentModuleIds")
            val targets = selection.strings("targetIds")
            toolchains.flatMap { toolchain ->
                val toolchainId = sdkIdeText(toolchain, "id")
                val provenance = decodeToolchain(toolchain)
                selection.strings("wrapperModes").map { wrapper ->
                    ScaffoldStarter(
                        id,
                        revision.longValue(),
                        toolchainId,
                        wrapper,
                        parents,
                        targets,
                        prerequisites,
                        catalogueRevision,
                        provenance,
                        targetFilter,
                    )
                }
            }
        }
    }

    private fun decodeToolchain(record: JsonNode): ScaffoldToolchain {
        val jvm = record.required("jvmTarget")
        val digest = sdkIdeText(record, "releaseDigest")
        require(jvm.isInt && jvm.intValue() > 0 && digest.matches(releaseDigest)) {
            "Sarga returned invalid starter toolchain evidence."
        }
        return ScaffoldToolchain(
            sdkIdeText(record, "sdkRevision"),
            digest,
            sdkIdeText(record, "gradleVersion"),
            sdkIdeText(record, "compilerVersion"),
            jvm.intValue(),
        )
    }

    private companion object {
        val releaseDigest = Regex("[0-9a-f]{64}")
    }
}

internal fun JsonNode.items(field: String): JsonNode =
    required(field).also { require(it.isArray) { "Sarga did not return a valid $field list." } }

internal fun JsonNode.strings(field: String): List<String> =
    items(field).map { checkNotNull(it.textValue()) { "Sarga returned a non-text value in $field." } }
