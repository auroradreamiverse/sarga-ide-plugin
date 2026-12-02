package aurora.dreamiverse.sarga.ide.service.authoring.completion

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

class CompletionServiceTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `retains current source suggestions when the installed catalogue checksum differs`() {
        val dir = Files.createDirectory(root.resolve("catalogue"))
        val sourceManifest = javaClass.getResourceAsStream("/catalogue/catalogue-manifest.json")
        checkNotNull(sourceManifest).use { Files.copy(it, dir.resolve("catalogue-manifest.json")) }
        Files.writeString(dir.resolve("catalogue-kotlin.json"), "{}")
        URLClassLoader(arrayOf(root.toUri().toURL()), null).use { resources ->
            val service = CompletionService(CatalogueReader(resources))
            val source = source("val scene = sceneDefinition\nsc", SourceDialect.KOTLIN)
            val correct = item("module.scene", source)
            val stale = item("module.scene.stale", source.copy(version = 1))
            val context = SemanticContext(source, source.text.length, null, null, listOf(correct, stale), emptySet(), emptyMap())

            val result = (service.complete(context) as Result.Success).value
            assertEquals(listOf(correct), result.items)
            assertEquals("catalogue.invalid", result.diagnostics.single().code)
            assertTrue(result.diagnostics.single().message.contains("checksum"))
            assertEquals(Result.Success(correct), service.resolve(context, correct.id))
            assertInstanceOf(Result.Failure::class.java, service.resolve(context, stale.id))
        }
    }

    @Test
    fun `rejects a cursor that splits a surrogate pair`() {
        val source = source("val text = \"🌸\"", SourceDialect.KOTLIN)
        val context = SemanticContext(source, source.text.indexOf("🌸") + 1, null, null, emptyList(), emptySet(), emptyMap())
        val result = assertInstanceOf(Result.Failure::class.java, CompletionService().complete(context))
        assertEquals("completion.position", result.diagnostics.single().code)
    }

    private fun item(id: String, source: SourceSnapshot): CompletionItem {
        val edit = SourceEdit(SourceSpan(source.uri, source.version, Range(source.text.length - 2, source.text.length)), "scene")
        return CompletionItem(id, "scene", null, "scene", emptyList(), emptyList(), null, edit)
    }

    private fun source(text: String, dialect: SourceDialect): SourceSnapshot {
        val workspace = WorkspaceRef("review", root.toUri(), 1)
        val target = TargetRef(workspace, ":art", "main", "sarga", "graph", dialect)
        return SourceSnapshot(target, root.resolve("Studio.sarga").toUri(), 2, text)
    }
}
