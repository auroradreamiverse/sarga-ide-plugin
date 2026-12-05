package aurora.dreamiverse.sarga.ide.service.authoring.analysis

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class AnalysisServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun reportsDiagnosticsAgainstTheLatestUnsavedDocument() {
        SargaSdkAdapter().use { sdk ->
            val saved = starter(sdk)
            val source = saved.copy(version = 3, text = saved.text + "\nfun unfinishedPreview(")
            val service = AnalysisService(sdk)
            val action = SourceQuery(source, "definition", 4, null, null, null)
            assertEquals("analysis.stale", failure(service.navigate(action)))
            val analysis = value(service.update(source))
            assertEquals(source, analysis.source)
            assertTrue(analysis.semanticTokens.isNotEmpty())
            assertTrue(analysis.outline.any { it.label == "MainModel" })
            assertTrue(analysis.folds.isNotEmpty())
            val locations = analysis.diagnostics.mapNotNull { it.authored }
            assertTrue(locations.any { it.range.start >= saved.text.length })
            assertTrue(locations.all { it.uri == source.uri && it.revision == source.version })
            assertEquals("analysis.position", failure(service.symbols(source, source.text.length + 1)))

            val current = source.copy(version = 4, text = saved.text + "\nfun previewExposure() = 2\n")
            val refreshed = value(service.update(current))
            assertTrue(refreshed.outline.any { it.label == "previewExposure" })
            assertEquals("analysis.stale", failure(service.update(source)))
            assertEquals("analysis.stale", failure(service.edit(action)))
            assertEquals(saved.text, Files.readString(Path.of(saved.uri)))
        }
    }

    @Test
    fun completesNavigatesAndPreviewsARenameUsingTheSameUnsavedSource() {
        SargaSdkAdapter().use { sdk ->
            val saved = starter(sdk)
            val text = saved.text + "\nfun shadeValue() = 1\nfun frameShade() = shadeValue()\n"
            val source = saved.copy(version = 8, text = text)
            val offset = text.lastIndexOf("shadeValue") + 2
            val action = SourceQuery(source, "definition", offset, null, null, null)
            val service = AnalysisService(sdk)
            value(service.update(source))

            val context = value(service.symbols(source, offset))
            assertEquals(source, context.source)
            assertEquals(offset, context.offset)
            val suggestion = context.symbols.single { it.label == "shadeValue" }
            val edit = checkNotNull(suggestion.edit)
            assertEquals(source.version, edit.span.revision)
            assertEquals("shadeValue", edit.replacement)

            val match = value(service.navigate(action)).items.single()
            assertEquals("shadeValue", match.label)
            assertEquals(source.version, match.source.revision)
            assertEquals("shadeValue", text.substring(match.source.range.start, match.source.range.end))
            val edits = value(service.edit(action.copy(action = "rename", text = "keyLightShade")))
            assertEquals(source.target, edits.target)
            assertFalse(edits.changes.isEmpty())
            assertTrue(edits.changes.all { it.span.revision == source.version && it.replacement == "keyLightShade" })
            assertEquals(saved.text, Files.readString(Path.of(saved.uri)))

            assertEquals("analysis.position", failure(service.navigate(action.copy(offset = -1))))
            val invalidRange = Range(text.length, text.length + 1)
            assertEquals("analysis.position", failure(service.edit(action.copy(selection = invalidRange))))
            service.close(source)
            assertEquals("analysis.stale", failure(service.symbols(source, offset)))
        }
    }

    @Test
    fun dropsARealSdkAnalysisWhenItsBufferClosesBeforeTheResponseIsDelivered() {
        SargaSdkAdapter().use { sdk ->
            val source = starter(sdk)
            val received = CountDownLatch(1)
            val deliver = CountDownLatch(1)
            val language =
                object : SdkLanguageAccess by sdk {
                    override fun analyse(
                        source: SourceSnapshot,
                        editDocuments: List<SourceSnapshot>?,
                    ) = sdk.analyse(source, editDocuments).also { result ->
                        value(result)
                        received.countDown()
                        check(
                            deliver.await(EDITOR_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        ) { "The editor did not release its pending analysis." }
                    }
                }
            val service = AnalysisService(language)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val response = executor.submit<String> { failure(service.update(source)) }
                val completed = received.await(EDITOR_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                assertTrue(completed, "The SDK did not return editor analysis.")
                service.close(source)
                deliver.countDown()
                assertEquals("analysis.stale", response.get(EDITOR_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            } finally {
                deliver.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun preservesTheConnectionDiagnosticWhenTheSelectedSdkIsUnavailable() {
        SargaSdkAdapter().use { sdk ->
            val saved = starter(sdk)
            val missing = root.resolve("missing-sdk")
            val source = saved.copy(target = saved.target.copy(sdk = missing.toString()))
            val result = AnalysisService(sdk).update(source)
            val diagnostic = assertInstanceOf(Result.Failure::class.java, result).diagnostics.single()
            assertEquals("sdk.connection", diagnostic.code)
            assertTrue(diagnostic.message.contains(missing.toString()))
            assertEquals(saved.text, Files.readString(Path.of(saved.uri)))
        }
    }

    @Test
    fun reviewsAGameplayMemberUsingTheLatestUnsavedInterfaceFromTheSameTarget() {
        SargaSdkAdapter().use { sdk ->
            val saved = starter(sdk)
            val source =
                saved.copy(
                    version = 7,
                    text = "package editorreview\nabstract class DraftCue : LightingCue {}\n",
                )
            val peer =
                saved.copy(
                    uri = Path.of(saved.uri).resolveSibling("LightingCue.sarga").toUri(),
                    version = 9,
                    text = "package editorreview\ninterface LightingCue { fun exposure(): Int }\n",
                )
            val service = AnalysisService(sdk)
            value(service.update(source))
            value(service.update(peer))
            val query = SourceQuery(source, "generateMembers", null, null, null, null)

            val context = value(service.editContext(query))
            val candidate = context.editCandidates.single { it.label == "exposure" }
            val selection = EditorActionSelection(typeSymbolId = candidate.symbolId, memberIds = listOf(candidate.id))
            val preview =
                value(service.edit(query.copy(selection = candidate.source.range, actionSelection = selection)))

            assertEquals(source, context.source)
            assertEquals(source.version, candidate.source.revision)
            assertTrue(
                preview.changes
                    .single()
                    .replacement
                    .contains("override fun exposure(): Int"),
            )
            assertEquals(saved.text, Files.readString(Path.of(saved.uri)))
            assertTrue(Files.notExists(Path.of(peer.uri)))

            assertEquals("analysis.position", failure(service.editContext(query.copy(offset = source.text.length + 1))))
            service.close(peer)
            val withoutPeer = value(service.editContext(query))
            assertTrue(withoutPeer.editCandidates.none { it.id == candidate.id })
            service.close(source)
            assertEquals("analysis.stale", failure(service.editContext(query)))
        }
    }

    private fun starter(sdk: SargaSdkAdapter): SourceSnapshot {
        val directory = root.toRealPath()
        val binary = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val workspace = WorkspaceRef("gallery", directory.toUri(), 1)
        val request =
            ScaffoldRequest(
                workspace,
                directory.toUri(),
                "gallery",
                "project",
                binary,
                SourceDialect.KOTLIN,
                "default",
                emptyList(),
                emptySet(),
                emptyList(),
                wrapper = true,
            )
        for (file in value(sdk.prepareScaffold(request))) {
            val path = directory.resolve(file.relativePath)
            Files.createDirectories(path.parent)
            Files.write(path, file.content.toByteArray())
        }
        val path = directory.resolve("src/main/sarga/example/Main.sarga")
        val target = TargetRef(workspace, ":", "main", binary, "gallery-graph", SourceDialect.KOTLIN)
        return SourceSnapshot(target, path.toUri(), 1, Files.readString(path))
    }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }

    private companion object {
        const val EDITOR_TIMEOUT_SECONDS = 30L
    }
}
