package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkEditorNavigationIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun findsTheUnsavedDeclarationAndPreviewsRenamingItsUses() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val path = project.root.resolve("src/main/sarga/example/Main.sarga").toRealPath()
        val original = Files.readString(path)
        val text = original + "\nfun shadeValue() = 1\nfun frameShade() = shadeValue()\n"
        val snapshot = SourceSnapshot(target, path.toUri(), 8L, text)
        val point = text.lastIndexOf("shadeValue") + 2
        val request = SourceQuery(snapshot, "definition", point, null, null, null)

        SargaSdkAdapter().use { adapter ->
            val language = value(adapter.bind(target)).language
            val position = value(language.navigate(request)).items.single()
            assertEquals("shadeValue", position.label)
            assertEquals(snapshot.version, position.source.revision)
            assertEquals("shadeValue", text.substring(position.source.range.start, position.source.range.end))

            val symbols =
                value(language.navigate(request.copy(action = "workspaceSymbols", offset = null, text = "shadeValue")))
            assertTrue(symbols.items.any { it.label == "shadeValue" && it.source.uri == snapshot.uri })
            val plan = value(language.edit(request.copy(action = "rename", text = "keyLightShade")))
            assertFalse(plan.changes.isEmpty())
            assertTrue(plan.changes.all { it.span.revision == snapshot.version && it.replacement == "keyLightShade" })
            assertEquals(original, Files.readString(path))
        }
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
