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

    @Test
    fun describesAnAuthoredCallAndHighlightsOnlyReferencesInTheCurrentOverlay() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val path = project.root.resolve("src/main/sarga/example/Main.sarga").toRealPath()
        val original = Files.readString(path)
        val material =
            SourceSnapshot(
                target,
                path.toUri(),
                9L,
                "package example\nfun materialPreview() = 0.35\nfun existingMaterial() = materialPreview()\n",
            )
        val preview =
            SourceSnapshot(
                target,
                path.resolveSibling("Preview.sarga").toUri(),
                12L,
                "package example\nfun selectedMaterial() = materialPreview() + materialPreview()\n",
            )
        val point = preview.text.indexOf("materialPreview") + 2
        val query = SourceQuery(preview, "hover", point, null, null, null, relatedDocuments = listOf(material))

        SargaSdkAdapter().use { adapter ->
            val language = value(adapter.bind(target)).language
            val hover = value(language.navigate(query)).items.single()
            val signature = value(language.navigate(query.copy(action = "signatureHelp"))).items.single()
            assertEquals("materialPreview(): Double", hover.label)
            assertEquals(hover.label, signature.label)
            assertEquals(preview.version, hover.source.revision)
            assertEquals(preview.uri, hover.source.uri)
            assertEquals(hover.source, signature.source)
            val references = value(language.navigate(query.copy(action = "references"))).items
            val countsByDocument = references.groupingBy { it.source.uri }.eachCount()
            assertEquals(mapOf(material.uri to 1, preview.uri to 2), countsByDocument)
            val highlighted = value(language.navigate(query.copy(action = "documentHighlight"))).items
            assertEquals(2, highlighted.size)
            assertTrue(highlighted.all { it.source.uri == preview.uri && it.source.revision == preview.version })
            val declaration = value(language.navigate(query.copy(action = "definition"))).items.single()
            assertEquals(material.uri, declaration.source.uri)
            assertEquals(material.version, declaration.source.revision)
            val range = declaration.source.range
            assertEquals("materialPreview", material.text.substring(range.start, range.end))
            assertEquals(original, Files.readString(path))
            assertFalse(Files.exists(Path.of(preview.uri)))
        }
    }

    @Test
    fun keepsNavigationUsableWhenTheSdkCannotDescribeALocalVariable() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val path = project.root.resolve("src/main/sarga/example/Main.sarga").toRealPath()
        val text =
            """
            package example
            fun previewMaterial(): String {
                val label = "Gold ring 🧪"
                return label
            }
            """.trimIndent()
        val source = SourceSnapshot(target, path.toUri(), 11L, text)
        val query = SourceQuery(source, "hover", text.lastIndexOf("label") + 2, null, null, null)
        SargaSdkAdapter().use { adapter ->
            val language = value(adapter.bind(target)).language
            when (val local = language.navigate(query)) {
                is Result.Failure -> {
                    assertEquals("EDITOR_ANALYSIS", local.diagnostics.single().code)
                }

                is Result.Success -> {
                    assertTrue(
                        local.value.items
                            .single()
                            .label
                            .contains("label"),
                    )
                }
            }
            val references = value(language.navigate(query.copy(action = "references"))).items
            val reference = references.single { it.source.range.start == text.lastIndexOf("label") }
            assertEquals(source.version, reference.source.revision)
            assertEquals("label", reference.label)
        }
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
