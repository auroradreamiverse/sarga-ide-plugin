package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkEditorAnalysisIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun analysesTheUnsavedStarterAndKeepsItsAnnotationsOnTheRequestedVersion() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val path = project.root.resolve("src/main/sarga/example/Main.sarga").toRealPath()
        val original = Files.readString(path)
        val unsaved = original + "\nfun unfinishedPreview("
        val snapshot = SourceSnapshot(target, path.toUri(), 7L, unsaved)

        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val capabilities = value(providers.project.capabilities(target))
            assertTrue("editor.analyze" in capabilities.available)
            assertTrue("source analysis" in capabilities.available)
            val analysis = value(providers.language.analyse(snapshot))
            assertEquals(snapshot, analysis.source)
            assertTrue(analysis.semanticTokens.isNotEmpty())
            assertTrue(analysis.outline.any { it.label == "MainModel" })
            assertTrue(analysis.folds.isNotEmpty())
            val locations = analysis.diagnostics.mapNotNull { it.authored }
            assertTrue(locations.any { it.range.start >= original.length })
            assertTrue(locations.all { it.uri == snapshot.uri && it.revision == snapshot.version })
            assertEquals(original, Files.readString(path))
        }
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
