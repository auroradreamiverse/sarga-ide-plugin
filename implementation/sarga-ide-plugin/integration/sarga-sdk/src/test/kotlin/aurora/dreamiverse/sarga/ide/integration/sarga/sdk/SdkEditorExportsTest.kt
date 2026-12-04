package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.time.Duration

/** Replays captured Course exports with changes an installed SDK cannot intentionally emit. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkEditorExportsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var requests: SdkIdeRequests
    private val exports = SdkEditorExports()
    private val capture get() = sdkObservationFixture("course-kotlin-public-exports.json")
    private val animation get() = capture.sdkRecords("items").first().deepCopy<ObjectNode>()
    private val map get() = capture.sdkRecords("items").last().deepCopy<ObjectNode>()
    private val module get() = map.sdkText("moduleId")
    private val fingerprint get() = map.sdkText("moduleFingerprint")
    private val expected get() = mapOf(module to fingerprint)

    @BeforeEach
    fun openTheRecordedCourseTarget() {
        replay = SdkRequestReplay(root, "course")
        val (generation, scope) = replay.requests.exportScope
        requests = SdkIdeRequests(replay.channel, "recorded-session", generation, scope + ("dialect" to "kotlin"))
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun loadsAndCachesTheExactPublicExportsAcrossPages() {
        val cursor = capture.sdkText("nextCursor")
        val restricted = map.put("state", "missingPrerequisites")
        val javaOnly = map.put("exportId", "java-course-map")
        (javaOnly.sdkRecords("applicability").single() as ObjectNode).put("dialect", "java")
        val animationId = animation.sdkText("exportId")
        val active = map.apply { putArray("applicability") }
        val mapId = active.sdkText("exportId")
        replay.respond("editor.exports.list", page(animation, restricted).put("nextCursor", cursor))
        replay.respond("editor.exports.list", page(animation, javaOnly, active).putNull("nextCursor"))

        val result = loaded()

        assertEquals(setOf(animationId, mapId), result.visibleIds)
        assertEquals(expected, result.fingerprints)
        assertEquals(active.sdkText("receiverType"), result.receivers[mapId])
        assertEquals(active.sdkText("resultType"), result.resultTypes[mapId])
        assertEquals(cursor, replay.payload(1).sdkText("cursor"))
        assertEquals(result, loaded())
        assertEquals(2L, replay.requestCount())
    }

    @Test
    fun rebuildsCompatibleExportsFromTheNarrowedEnumeration() {
        val mismatch = ":authoring.blender.core"
        val incompatible = animation.put("moduleId", mismatch).put("moduleFingerprint", "b".repeat(64))
        val previouslyVisible = map
        val unavailable = map.put("state", "missingPrerequisites")
        replay.respond("editor.exports.list", page(previouslyVisible, incompatible).put("nextCursor", "old-page"))
        replay.respond("editor.exports.list", page(unavailable).put("revision", "narrowed-selection"))

        val result = loaded(expected + (mismatch to "a".repeat(64)))

        assertEquals(emptySet<String>(), result.visibleIds)
        assertEquals(expected + (mismatch to "b".repeat(64)), result.fingerprints)
        assertEquals(listOf(module), replay.payload(1).strings("moduleIds"))
        assertFalse(replay.payload(1).has("cursor"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["revision", "cursor", "empty cursor", "cursor type", "module", "fingerprint", "identity"])
    fun failsClosedWhenTheSdkChangesAnExportPage(dimension: String) {
        val cursor = capture.sdkText("nextCursor")
        val first = page(map).put("nextCursor", cursor)
        val next = page(map)
        val item = next.sdkRecords("items").single() as ObjectNode
        val expectedProblem =
            when (dimension) {
                "revision" -> {
                    next.put("revision", "other")
                    "changed during discovery"
                }

                "cursor" -> {
                    next.put("nextCursor", cursor)
                    "cursor did not advance"
                }

                "empty cursor" -> {
                    next.put("nextCursor", "")
                    "cursor did not advance"
                }

                "cursor type" -> {
                    next.put("nextCursor", 2)
                    "requires text for nextCursor"
                }

                "module" -> {
                    item.put("moduleId", ":unselected")
                    "outside the selected catalogue modules"
                }

                "fingerprint" -> {
                    item.put("moduleFingerprint", "other")
                    "inconsistent fingerprints"
                }

                else -> {
                    item.put("receiverType", "OtherReceiver")
                    "export identity"
                }
            }
        replay.respond("editor.exports.list", first)
        replay.respond("editor.exports.list", next)

        val result = loaded()

        assertEquals(emptySet<String>(), result.visibleIds)
        val diagnostic = result.diagnostics.single()
        assertEquals("sdk.editor-exports", diagnostic.code)
        assertTrue(diagnostic.message.contains(expectedProblem), diagnostic.message)
        assertEquals(2L, replay.requestCount())
    }

    @Test
    fun preservesTheSdkDenialAndSkipsDiscoveryWithoutCatalogueModules() {
        assertEquals(SdkExportVisibility(), loaded(emptyMap()))
        assertEquals(0L, replay.requestCount())
        replay.fail("editor.exports.list", "STALE_SELECTION")
        val result = loaded()
        assertEquals(emptySet<String>(), result.visibleIds)
        assertEquals("STALE_SELECTION", result.diagnostics.single().code)
    }

    private fun page(vararg items: JsonNode): ObjectNode =
        capture.deepCopy<ObjectNode>().apply {
            remove("nextCursor")
            putArray("items").addAll(items.toList())
        }

    private fun loaded(selection: Map<String, String> = expected): SdkExportVisibility =
        assertTimeoutPreemptively<SdkExportVisibility>(Duration.ofSeconds(10)) {
            var result = exports.visible(requests, selection)
            while (result.loading) {
                Thread.sleep(10)
                result = exports.visible(requests, selection)
            }
            result
        }
}
