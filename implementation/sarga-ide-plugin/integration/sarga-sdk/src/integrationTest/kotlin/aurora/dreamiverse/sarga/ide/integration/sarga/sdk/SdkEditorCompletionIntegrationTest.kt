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
class SdkEditorCompletionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsTheNativeCompletionEditPinnedToTheUnsavedSource() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val path = project.root.resolve("src/main/sarga/example/Main.sarga").toRealPath()
        val original = Files.readString(path)
        val text = original + "\nfun shadeValue() = 1\nfun frameShade() = shadeValue()\n"
        val snapshot = SourceSnapshot(target, path.toUri(), 9L, text)
        val offset = text.lastIndexOf("shadeValue") + 2

        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            assertTrue("editor.complete" in value(providers.project.capabilities(target)).available)
            val context = value(providers.language.symbols(snapshot, offset))
            val suggestion = context.symbols.single { it.label == "shadeValue" }
            val change = checkNotNull(suggestion.edit)
            assertEquals(snapshot, context.source)
            assertEquals(offset, context.offset)
            assertEquals(snapshot.version, change.span.revision)
            assertEquals("shadeValue", change.replacement)
            assertEquals("shadeValue", text.substring(change.span.range.start, change.span.range.end))
            assertTrue(context.accessibleExports.any { it.contains("shadeValue") })
            assertEquals(original, Files.readString(path))
        }
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
