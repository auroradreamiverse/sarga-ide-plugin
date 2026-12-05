package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** Uses the installed SDK's Kotlin completion and public export for the authored Course Unreal launch. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkEditorCompletionTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var completion: SdkEditorCompletion
    private lateinit var original: SourceSnapshot
    private lateinit var captured: ObjectNode
    private lateinit var exports: ObjectNode
    private val launch get() = captured.items("items").single()
    private val export get() = exports.items("items").single()
    private val module get() = sdkIdeText(export, "moduleId")
    private val fingerprint get() = sdkIdeText(export, "moduleFingerprint")
    private val launchId get() = sdkIdeText(launch, "exportId")
    private val offset get() = original.text.indexOf(".launch(") + 4

    @BeforeEach
    fun loadTheRecordedKotlinCourseCompletion() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-course-completion")
        completion = SdkEditorCompletion(replay.channel)
        val project = replay.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        val evidence =
            checkNotNull(javaClass.getResourceAsStream("/sdk-editor-replies/course-kotlin-completion.json"))
                .use { sdkIdeJson.readTree(it) }
        captured = evidence.required("completion") as ObjectNode
        exports = evidence.required("exports") as ObjectNode
        val source = project.resolve("src/main/sarga/example/Course.sarga")
        Files.createDirectories(source.parent)
        original = SourceSnapshot(replay.target, source.toUri(), 23, sdkIdeText(evidence, "source"))
        (launch.required("edit").required("range") as ObjectNode).put("uri", original.uri.toASCIIString())
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun keepsTheNativeLaunchSuggestionWithoutLoadingAnUnselectedCatalogue() {
        replay.respond("editor.complete", captured)

        val result = completed()

        assertLaunch(result)
        assertEquals("UnrealToolApi", result.receiver)
        assertEquals(setOf(launchId), result.accessibleExports)
        assertTrue(result.moduleFingerprints.isEmpty())
        assertNull(result.expectedType)
        assertFalse(result.incomplete)
        assertEquals(1L, replay.requestCount())
        val cursor = replay.payload(0).required("cursor")
        assertEquals(22, cursor.required("start").required("line").intValue())
        assertEquals(42, cursor.required("start").required("character").intValue())
        assertEquals(original.uri.toASCIIString(), sdkIdeText(cursor, "uri"))
        assertEquals("23", sdkIdeText(cursor, "revision"))
        assertFalse(Files.exists(Path.of(original.uri)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["matched", "fingerprint changed", "native denial"])
    fun offersTheBundledLaunchOnlyWhenTheSdkPublicExportMatches(reason: String) {
        val expected = mapOf(module to if (reason == "fingerprint changed") "0".repeat(64) else fingerprint)
        if (reason == "native denial") {
            replay.fail("editor.exports.list", "STALE_SELECTION")
        } else {
            replay.respond("editor.exports.list", exports)
        }
        loadExports(expected)
        replay.respond("editor.complete", captured)

        val result = completed(expected)

        assertLaunch(result)
        if (reason == "matched") {
            assertEquals(sdkIdeText(export, "receiverType"), result.receiver)
            assertEquals(expected, result.moduleFingerprints)
            assertEquals(setOf(launchId), result.accessibleExports)
            assertEquals(sdkIdeText(export, "resultType"), result.catalogueResultTypes[launchId])
        } else {
            assertEquals("UnrealToolApi", result.receiver)
            assertTrue(result.accessibleExports.isEmpty())
            assertTrue(result.catalogueResultTypes.isEmpty())
        }
        if (reason == "native denial") {
            assertEquals("STALE_SELECTION", result.catalogueDiagnostics.single().code)
        }
        assertEquals(listOf(module), replay.payload(0).strings("moduleIds"))
        assertEquals(2L, replay.requestCount())
    }

    @Test
    fun marksAnIncompleteNativePageWhileRetainingTheFirstLegalSuggestion() {
        captured.put("nextCursor", "course-launch-continuation")
        replay.respond("editor.complete", captured)

        val result = completed()

        assertLaunch(result)
        assertTrue(result.incomplete)
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun displaysAnEmptyListWhenTheSdkFindsNoLegalSymbolAtThisCursor() {
        captured.putArray("items")
        replay.respond("editor.complete", captured)

        val result = completed()

        assertTrue(result.symbols.isEmpty())
        assertNull(result.receiver)
        assertTrue(result.accessibleExports.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["source revision", "source URI", "wrong coordinate"])
    fun rejectsANativeEditThatCannotBeAppliedToTheUnsavedSource(reason: String) {
        val range = launch.required("edit").required("range") as ObjectNode
        when (reason) {
            "source revision" -> {
                range.put("revision", "22")
            }

            "source URI" -> {
                range.put(
                    "uri",
                    replay.scope.root
                        .resolve("Unrelated.sarga")
                        .toUri()
                        .toASCIIString(),
                )
            }

            else -> {
                (range.required("end") as ObjectNode).put("character", 4000)
            }
        }
        replay.respond("editor.complete", captured)

        val result = completion.symbols(original, offset, emptyMap()) as Result.Failure

        assertEquals("sdk.editor-completion", result.diagnostics.single().code)
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun preservesTheOriginalNativeErrorWhenTheCourseCompletionCannotBeResolved() {
        replay.fail("editor.complete", "EDITOR_SOURCE_STALE")

        val result = completion.symbols(original, offset, emptyMap()) as Result.Failure

        assertEquals("EDITOR_SOURCE_STALE", result.diagnostics.single().code)
        assertEquals(1L, replay.requestCount())
    }

    private fun assertLaunch(result: SemanticContext) {
        val symbol = result.symbols.single()
        assertEquals("launch", symbol.label)
        assertEquals("launch", symbol.insertion)
        val edit = checkNotNull(symbol.edit)
        assertEquals("launch", original.text.substring(edit.span.range.start, edit.span.range.end))
        assertEquals(original.version, edit.span.revision)
        assertEquals(original.uri, edit.span.uri)
    }

    private fun completed(modules: Map<String, String> = emptyMap()): SemanticContext =
        (completion.symbols(original, offset, modules) as Result.Success).value

    private fun loadExports(expected: Map<String, String>) {
        val warmed =
            replay.channel.editorScope(original.target) { session, selected ->
                session.editor(selected, "editor.exports.list") { requests ->
                    assertTimeoutPreemptively<Result<SdkExportVisibility>>(Duration.ofSeconds(10)) {
                        var visibility = session.editorExports.visible(requests, expected)
                        while (visibility.loading) {
                            Thread.sleep(10)
                            visibility = session.editorExports.visible(requests, expected)
                        }
                        Result.success(visibility)
                    }
                }
            }
        assertTrue(warmed is Result.Success)
    }
}
