package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.nio.file.Files
import java.nio.file.Path

/** Feeds the installed SDK's one-row Course capability pages through the real request client. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkCapabilityPaginationTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var requests: SdkIdeRequests
    private lateinit var pages: List<ObjectNode>
    private val operationIds = setOf("editor.edits.preview", "debug.attach", "media.render.options")

    @BeforeEach
    fun bindTheExactSdkPageScope() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-sdk-host")
        Files.writeString(replay.scope.root.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        requests = replay.channel.ide.projectRequests(replay.target)
        val scope = requests.exportScope.second
        pages =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-capability-pages.json"))
                .use { sdkIdeJson.readTree(it).map { page -> page as ObjectNode } }
        for (page in pages) {
            val effective = record(page).required("effectiveScope") as ObjectNode
            for ((key, value) in scope) effective.put(key, value)
            val facts = page.required("projectFacts") as ObjectNode
            facts.put("graphRevision", scope.getValue("graphRevision"))
        }
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun retainsCourseTargetFactsAndEditorActionsAcrossNativePages() {
        queuePages()
        val snapshot = (requests.capabilities(operationIds) as Result.Success).value
        val capabilities = snapshot.capabilities
        assertEquals(pages.first().required("projectFacts"), snapshot.projectFacts)
        assertTrue(capabilities.available.containsAll(operationIds))
        assertTrue("editor.edits.preview.rename" in capabilities.available)
        assertTrue("editor.edits.preview.format" in capabilities.available)
        assertTrue(capabilities.unavailable.isEmpty())
        val game = checkNotNull(capabilities.gameTarget)
        assertEquals("unreal", game.engine)
        assertEquals("client", game.target.role)
        assertEquals(":course", game.target.targetId)
        assertEquals(sdkIdeText(pages[1], "nextCursor"), sdkIdeText(replay.payload(2), "cursor"))
        assertEquals(operationIds, replay.payload(2).strings("operationIds").toSet())
    }

    @ParameterizedTest
    @CsvSource(
        "cursor type,Sarga did not return nextCursor.",
        "repeated cursor,Sarga repeated a capability catalogue cursor.",
        "changed revision,Sarga changed capability revision across pages.",
        "duplicate operation,Sarga repeated operation availability for editor.edits.preview.",
        "foreign scope,Sarga returned availability for an incompatible contract or a different selection.",
        "foreign facts,Sarga changed project facts across capability pages.",
        "wrong target,Sarga returned facts for a different game target.",
        "incomplete catalogue,Sarga returned incomplete or unrelated operation availability.",
    )
    fun refusesIncompleteOrUnrelatedCapabilityPages(
        scenario: String,
        message: String,
    ) {
        val first = pages.first()
        val second = pages[1]
        when (scenario) {
            "cursor type" -> {
                first.put("nextCursor", 42)
            }

            "repeated cursor" -> {
                second.put("nextCursor", sdkIdeText(first, "nextCursor"))
            }

            "changed revision" -> {
                second.put("revision", "another-graph")
            }

            "duplicate operation" -> {
                second.putArray("items").add(record(first))
            }

            "foreign scope" -> {
                (record(first).required("effectiveScope") as ObjectNode).put("targetId", ":foreign")
            }

            "foreign facts" -> {
                (second.required("projectFacts") as ObjectNode).put("graphRevision", "other-graph")
            }

            "wrong target" -> {
                pages.forEach { page ->
                    (page.required("projectFacts").required("gameTarget") as ObjectNode).put("targetId", ":foreign")
                }
            }

            else -> {
                pages.last().putArray("items")
            }
        }
        queuePages()
        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                requests.capabilities(operationIds)
            }
        assertEquals(message, failure.message)
        if (scenario == "cursor type") assertEquals(1L, replay.requestCount())
    }

    @Test
    fun retainsQualifiedEditorActionsWhileShowingNativePrerequisites() {
        val current = record(pages[1])
        current.put("state", "missingPrerequisites")
        current
            .withArray("prerequisites")
            .addObject()
            .put("code", "LIVE_DEBUG_UNAVAILABLE")
            .put("message", "The Course process has no active debugger.")
        val actions = record(pages[0]).required("features").items("actions")
        val rename = actions.single { sdkIdeText(it, "kind") == "rename" } as ObjectNode
        rename.put("state", "unsupported")
        rename.putArray("prerequisites")
        queuePages()
        val available = (requests.capabilities(operationIds) as Result.Success).value.capabilities
        assertEquals("LIVE_DEBUG_UNAVAILABLE", available.unavailable.getValue("debug.attach").code)
        assertEquals("sdk.unsupported", available.unavailable.getValue("editor.edits.preview.rename").code)
        assertTrue("editor.edits.preview.format" in available.available)
    }

    @ParameterizedTest
    @CsvSource(
        "schema version,Sarga returned availability for an incompatible contract or a different selection.",
        "scope revision,Sarga returned availability for an incompatible contract or a different selection.",
        "consistent but foreign facts,Sarga returned project facts for a different selection.",
        "wrong action shape,Sarga returned invalid editor action capability records.",
        "duplicate supported action,Sarga repeated availability for editor.edits.preview.rename.",
        "duplicate unavailable action,Sarga repeated availability for editor.edits.preview.rename.",
    )
    fun refusesCapabilityDataThatCannotIdentifyTheCurrentCourseEditor(
        reason: String,
        expected: String,
    ) {
        val edit = record(pages.first())
        val features = edit.required("features") as ObjectNode
        when (reason) {
            "schema version" -> {
                edit.put("contractVersion", 2)
            }

            "scope revision" -> {
                (edit.required("effectiveScope") as ObjectNode).put("revision", "other")
            }

            "consistent but foreign facts" -> {
                pages.forEach { page ->
                    (page.required("projectFacts") as ObjectNode).put("targetId", ":other")
                }
            }

            "wrong action shape" -> {
                features.putObject("actions")
            }

            else -> {
                val actions = features.withArray("actions")
                val rename = actions.single { sdkIdeText(it, "kind") == "rename" } as ObjectNode
                if (reason == "duplicate unavailable action") {
                    rename.put("state", "unsupported")
                    rename.putArray("prerequisites")
                }
                actions.add(rename.deepCopy())
            }
        }
        queuePages()

        val failure = assertThrows(IllegalArgumentException::class.java) { requests.capabilities(operationIds) }

        assertEquals(expected, failure.message)
    }

    @Test
    fun rejectsAnUnknownDebuggerAvailabilityStateRatherThanOfferingAttach() {
        record(pages[1]).put("state", "queued")
        queuePages()

        val failure = assertThrows(IllegalStateException::class.java) { requests.capabilities(operationIds) }

        assertEquals("Sarga returned an unknown availability state for debug.attach.", failure.message)
    }

    @Test
    fun retainsTheEditorCapabilityWhenAnOlderSdkDoesNotEnumerateItsActions() {
        val edit = record(pages.first())
        (edit.required("features") as ObjectNode).remove("actions")
        queuePages()

        val capability = (requests.capabilities(operationIds) as Result.Success).value.capabilities

        assertTrue("editor.edits.preview" in capability.available)
        assertTrue(capability.available.none { it.startsWith("editor.edits.preview.") })
    }

    @Test
    fun propagatesAnExpiredContinuationWithoutReturningAPartialSelection() {
        replay.respond("capabilities.list", pages.first())
        replay.fail("capabilities.list", "CURSOR_EXPIRED")
        val rejected = requests.capabilities(operationIds) as Result.Failure
        assertEquals("CURSOR_EXPIRED", rejected.diagnostics.single().code)
        assertEquals(2L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource(
        "qualified,,1",
        "unchanged local,sdk.unsupported,0",
        "foreign workspace,sdk.workspace,0",
        "native prerequisite,LIVE_DEBUG_UNAVAILABLE,1",
        "native denial,OPERATION_UNAVAILABLE,1",
        "foreign scope,sdk.debug-capabilities,1",
    )
    fun reportsWhetherTheCourseDestinationCanAttachADebugger(
        state: String,
        expected: String?,
        requests: Long,
    ) {
        val selected = replay.target
        val destination = if (state == "unchanged local") "local" else "desktop-standalone"
        val target =
            if (state == "foreign workspace") {
                selected.copy(workspace = selected.workspace.copy(revision = selected.workspace.revision + 1))
            } else {
                selected
            }
        val page = pages[1].deepCopy().apply { remove("nextCursor") }
        val capability = record(page)
        when (state) {
            "qualified" -> {
                replay.respond("capabilities.list", page)
            }

            "native prerequisite" -> {
                capability.put("state", "missingPrerequisites")
                capability
                    .withArray("prerequisites")
                    .addObject()
                    .put("code", "LIVE_DEBUG_UNAVAILABLE")
                    .put("message", "The Course process has no active debugger.")
                replay.respond("capabilities.list", page)
            }

            "native denial" -> {
                replay.fail("capabilities.list", "OPERATION_UNAVAILABLE")
            }

            "foreign scope" -> {
                (capability.required("effectiveScope") as ObjectNode).put("targetId", ":another-course")
                replay.respond("capabilities.list", page)
            }
        }

        val result = SdkNativeDebugger(replay.channel).checkManagedAttach(target, destination)
        if (expected == null) {
            assertEquals(Result.Success(Unit), result)
        } else {
            assertEquals(expected, (result as Result.Failure).diagnostics.single().code)
        }
        assertEquals(requests, replay.requestCount())
    }

    private fun queuePages() = pages.forEach { replay.respond("capabilities.list", it) }

    private fun record(page: JsonNode): ObjectNode = page.items("items").single() as ObjectNode
}
