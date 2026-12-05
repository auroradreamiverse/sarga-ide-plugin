package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkStarterCatalogueTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var query: ScaffoldStarterQuery

    @BeforeEach
    fun bindToTheRecordedStarterCatalogue() {
        replay = SdkRequestReplay(root, "main")
        val workspace = replay.target.workspace
        query = ScaffoldStarterQuery(workspace, workspace.root, "project", replay.target.sdk, SourceDialect.KOTLIN)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun collectsBothProjectChoicesFromTheSameSdkCatalogueRevision() {
        val page = recorded()
        val choices = page.items("items")
        val first = page.deepCopy().put("nextCursor", "native-projects")
        first.putArray("items").add(choices[0])
        val second = page.deepCopy()
        second.putArray("items").add(choices[1])
        replay.respond(OPERATION, first)
        replay.respond(OPERATION, second)
        val filter = listOf(":main", ":client")
        val starters = listed(query.copy(targetIds = filter))
        assertEquals(listOf("model-test", "unreal-game"), starters.map(ScaffoldStarter::id))
        assertEquals(listOf(21, 21), starters.map { it.toolchain?.jvmTarget })
        assertEquals(setOf(filter), starters.map { it.targetFilter }.toSet())
        assertFalse(replay.payload(0).has("cursor"))
        assertEquals("native-projects", sdkIdeText(replay.payload(1), "cursor"))
        assertEquals(filter, replay.payload(1).strings("targetIds"))
    }

    @Test
    fun exposesUnrealButOmitsTheKotlinOnlyModelStarterForJavaProjects() {
        replay.respond(OPERATION, recorded())
        val starter = listed(query.copy(dialect = SourceDialect.JAVA, targetIds = emptyList())).single()
        assertEquals("java", sdkIdeText(replay.payload(0), "dialect"))
        assertFalse(replay.payload(0).has("targetIds"))
        assertEquals("unreal-game", starter.id)
        assertEquals(listOf("desktop", "desktop-android"), starter.gameCombinations.map { it.selection.combinationId })
        assertEquals(
            setOf("editor", "client", "dedicatedServer", "content"),
            starter.gameCombinations
                .first()
                .selection.targets
                .map { it.role }
                .toSet(),
        )
    }

    @Test
    fun requiresExactStarterAndGameSelectionsAndPreservesTheAndroidPrerequisite() {
        val page = recorded()
        repeat(5) { replay.respond(OPERATION, page) }
        val starters = listed(query)
        val catalogue = SdkStarterCatalogue()
        val game = starters.single { it.id == "unreal-game" }
        val desktop = game.gameCombinations.first().selection
        val android = game.gameCombinations.last().selection
        assertTrue(catalogue.available(replay.requests, query, game, desktop) is Result.Success)
        val disabled = catalogue.available(replay.requests, query, game, android) as Result.Failure
        assertEquals("UNREAL_ANDROID_TOOLCHAIN_REQUIRED", disabled.diagnostics.single().code)
        val wrongSelection =
            catalogue.available(
                replay.requests,
                query,
                game,
                desktop.copy(engineBaseline = "different"),
            ) as Result.Failure
        assertEquals("sdk.starter-game-selection", wrongSelection.diagnostics.single().code)
        val stale =
            catalogue.available(
                replay.requests,
                query,
                game.copy(catalogueRevision = "old"),
                desktop,
            ) as Result.Failure
        assertEquals("sdk.starter-stale", stale.diagnostics.single().code)
    }

    @Test
    fun preservesStarterPrerequisitesWithoutAttemptingAPlan() {
        val page = recorded()
        val starter = page.items("items").first() as ObjectNode
        starter
            .withArray("prerequisites")
            .addObject()
            .put("code", "JDK_REQUIRED")
            .put("message", "The SDK JDK is unavailable.")
        replay.respond(OPERATION, page)
        replay.respond(OPERATION, page)
        val selected = listed(query).single { it.id == "model-test" }
        val refused = SdkStarterCatalogue().available(replay.requests, query, selected, null) as Result.Failure
        assertEquals("JDK_REQUIRED", refused.diagnostics.single().code)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "stale revision", "duplicate starter", "conflicting starter facts", "repeated cursor",
            "numeric cursor", "blank cursor",
        ],
    )
    fun refusesBrokenContinuationEvidence(dimension: String) {
        val page = recorded()
        val first = page.deepCopy().put("nextCursor", "next-page")
        first.putArray("items").add(page.items("items").first())
        val next = page.deepCopy()
        next.putArray("items").add(page.items("items").last())
        when (dimension) {
            "stale revision" -> {
                next.put("revision", "other")
            }

            "duplicate starter" -> {
                next.putArray("items").add(page.items("items").first())
            }

            "conflicting starter facts" -> {
                val renamed = page.items("items").first().deepCopy<ObjectNode>()
                renamed
                    .withArray("prerequisites")
                    .addObject()
                    .put("code", "JDK_REQUIRED")
                    .put("message", "The SDK JDK is unavailable.")
                next.putArray("items").add(renamed)
            }

            "repeated cursor" -> {
                next.put("nextCursor", "next-page")
            }

            "numeric cursor" -> {
                first.put("nextCursor", 1)
            }

            else -> {
                first.put("nextCursor", " ")
            }
        }
        replay.respond(OPERATION, first)
        replay.respond(OPERATION, next)
        assertThrows(IllegalArgumentException::class.java) { SdkStarterCatalogue().list(replay.requests, query) }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "revision overflow", "revision fraction", "zero revision", "jdk as text", "jdk zero", "release digest",
            "duplicate combination", "empty targets", "duplicate targets",
        ],
    )
    fun refusesAnInvalidStarterToolchainOrGameRegistration(dimension: String) {
        val page = recorded()
        val game = page.items("items").last() as ObjectNode
        val toolchain = game.items("toolchains").single() as ObjectNode
        val combinations = game.withArray("gameCombinations")
        val selection = combinations.first().required("selection") as ObjectNode
        when (dimension) {
            "revision overflow" -> game.set<JsonNode>("revision", sdkIdeJson.readTree("18446744073709551617"))
            "revision fraction" -> game.put("revision", 1.5)
            "zero revision" -> game.put("revision", 0)
            "jdk as text" -> toolchain.put("jvmTarget", "21")
            "jdk zero" -> toolchain.put("jvmTarget", 0)
            "release digest" -> toolchain.put("releaseDigest", "unverified")
            "duplicate combination" -> combinations.add(combinations.first().deepCopy<ObjectNode>())
            "empty targets" -> selection.putArray("targets")
            else -> selection.withArray("targets").add(selection.items("targets").first().deepCopy<ObjectNode>())
        }
        replay.respond(OPERATION, page)
        assertThrows(IllegalArgumentException::class.java) { SdkStarterCatalogue().list(replay.requests, query) }
    }

    @Test
    fun propagatesAnUnavailableCatalogueWithItsSdkDiagnostic() {
        replay.fail(OPERATION, "STARTERS_UNAVAILABLE")
        val result = SdkStarterCatalogue().list(replay.requests, query) as Result.Failure
        assertEquals("STARTERS_UNAVAILABLE", result.diagnostics.single().code)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "legacy catalogue revision",
            "legacy toolchain details",
            "changed wrapper",
            "changed starter revision",
        ],
    )
    fun checksAnAlreadySelectedStarterAgainstTheCurrentSdkDeclaration(reason: String) {
        repeat(2) { replay.respond(OPERATION, recorded()) }
        val model = listed(query).single { it.id == "model-test" }
        val selected =
            when (reason) {
                "legacy catalogue revision" -> model.copy(catalogueRevision = null)
                "legacy toolchain details" -> model.copy(toolchain = null)
                "changed wrapper" -> model.copy(wrapperMode = "different-wrapper")
                else -> model.copy(revision = model.revision + 1)
            }

        val checked = SdkStarterCatalogue().available(replay.requests, query, selected, null)

        if (reason.startsWith("legacy")) {
            assertTrue(checked is Result.Success)
        } else {
            assertEquals("sdk.starter-stale", (checked as Result.Failure).diagnostics.single().code)
        }
        assertEquals(2L, replay.requestCount())
    }

    private fun listed(request: ScaffoldStarterQuery): List<ScaffoldStarter> =
        (SdkStarterCatalogue().list(replay.requests, request) as Result.Success).value

    private fun recorded(): ObjectNode = sdkObservationFixture("project-starters.json") as ObjectNode

    private companion object {
        const val OPERATION = "project.starters.list"
    }
}
