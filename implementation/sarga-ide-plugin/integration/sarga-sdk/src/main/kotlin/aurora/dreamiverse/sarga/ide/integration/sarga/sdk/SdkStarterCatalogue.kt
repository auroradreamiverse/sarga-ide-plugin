package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GameStarterSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldToolchain
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StarterGameCombination
import com.fasterxml.jackson.databind.JsonNode

/** Reads starter choices from the active SDK and checks them again before asking it to plan. */
internal class SdkStarterCatalogue {
    fun list(
        requests: SdkIdeRequests,
        query: ScaffoldStarterQuery,
    ): Result<List<ScaffoldStarter>> {
        val starters = mutableListOf<ScaffoldStarter>()
        val selections = mutableSetOf<List<String>>()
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
                        val key =
                            listOf(starter.id, starter.revision.toString(), starter.toolchainId, starter.wrapperMode)
                        require(selections.add(key)) { "Sarga returned a duplicate starter choice." }
                        starters.add(starter)
                    }
                    cursor = if (page.value.hasNonNull("nextCursor")) sdkIdeText(page.value, "nextCursor") else null
                    require(cursor == null || cursors.add(cursor)) { "Sarga repeated a starter catalogue cursor." }
                }
            }
        } while (cursor != null)
        return Result.success(starters)
    }

    fun available(
        requests: SdkIdeRequests,
        query: ScaffoldStarterQuery,
        selected: ScaffoldStarter,
        game: GameStarterSelection?,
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
                        availableGame(current, query.dialect, game)
                    }
                }
            }
        }

    private fun availableGame(
        starter: ScaffoldStarter,
        dialect: SourceDialect,
        selected: GameStarterSelection?,
    ): Result<Unit> {
        if (starter.gameCombinations.isEmpty() && selected == null) return Result.success(Unit)
        val current = starter.gameCombinations.singleOrNull { it.selection == selected && dialect in it.dialects }
        return when {
            current == null -> sdkFailure("sdk.starter-game-selection", "Choose a current SDK game combination.")
            current.prerequisites.isNotEmpty() -> Result.failure(current.prerequisites)
            else -> Result.success(Unit)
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
        val combinations =
            if (starter.has("gameCombinations")) {
                starter.items("gameCombinations").map(::decodeCombination)
            } else {
                emptyList()
            }
        val games = combinations.filter { query.dialect in it.dialects }
        require(games.distinctBy { it.selection.combinationId }.size == games.size) {
            "Sarga returned duplicate game starter combinations."
        }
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
                        games,
                    )
                }
            }
        }
    }

    private fun decodeCombination(record: JsonNode): StarterGameCombination {
        val selection = record.required("selection")
        val targets = selection.items("targets").map(::sdkGameTarget)
        require(targets.isNotEmpty() && targets.distinctBy { it.targetId }.size == targets.size) {
            "Sarga returned a game combination with invalid target identities."
        }
        return StarterGameCombination(
            GameStarterSelection(
                sdkIdeText(selection, "combinationId"),
                sdkIdeText(selection, "engine"),
                sdkIdeText(selection, "engineBaseline"),
                selection.strings("moduleIds"),
                targets,
            ),
            record.strings("dialects").map { id -> SourceDialect.entries.single { it.id == id } },
            sdkIdeDiagnostics(record, "prerequisites"),
        )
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
