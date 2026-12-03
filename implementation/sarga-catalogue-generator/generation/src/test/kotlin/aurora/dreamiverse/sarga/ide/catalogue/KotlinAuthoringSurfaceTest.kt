package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path

class KotlinAuthoringSurfaceTest {
    @Test
    fun selectsOnlyPublicCallablePreviewMembers() {
        val surface = read(previewSource)

        val preview =
            surface.single {
                it.qualifiedName == "studio.preview.Preview" && it.kind == DeclarationKind.CONSTRUCTOR
            }
        assertEquals(listOf(ParameterSyntax("platform", "Int")), preview.parameters)
        val standalone =
            surface.single {
                it.qualifiedName == "studio.preview.Standalone" && it.kind == DeclarationKind.CONSTRUCTOR
            }
        assertEquals(listOf(ParameterSyntax("platform", "String")), standalone.parameters)
        val camera =
            surface.single {
                it.qualifiedName == "studio.preview.Preview.Camera" && it.kind == DeclarationKind.CONSTRUCTOR
            }
        assertEquals("studio.preview.Preview", camera.receiver)
        assertNull(camera.importPath)
        val label = surface.single { it.qualifiedName == "studio.preview.Preview.label" }
        assertEquals(DeclarationKind.VALUE, label.kind)
        assertEquals("String", label.returnType)
        assertEquals("studio.preview.Preview", label.receiver)
        assertEquals("Role.CLIENT", surface.single { it.qualifiedName.endsWith(".Role.CLIENT") }.invocation)
        val absent = setOf("mode", "staged", "internalProfile", "obsolete")
        assertFalse(surface.any { it.qualifiedName.substringAfterLast('.') in absent })
        val functions = surface.filter { it.kind == DeclarationKind.FUNCTION }.map { it.qualifiedName }.toSet()
        assertEquals(setOf("studio.preview.browse", "studio.preview.inspect"), functions)
        val declarationOnly = setOf("Role", "PreviewOnly", "Toolchain", "Target", "Platform")
        assertFalse(
            surface.any {
                it.kind == DeclarationKind.CONSTRUCTOR && it.qualifiedName.substringAfterLast('.') in declarationOnly
            },
        )
    }

    @Test
    fun preservesUnnamedPackageAndOnlyUsesBlockPlaceholderForUnitCallbacks() {
        val surface =
            read(
                """
                object Preview {
                    val platform = "desktop"
                }

                class Scene
                fun measure(listener: (Long) -> Unit) {}
                fun title(build: () -> String) = build()
                fun pipeline(configure: () -> Unit) = configure()
                fun layout(configure: () -> kotlin.Unit) = configure()
                """,
            )
        val scene = surface.single { it.qualifiedName == "Scene" && it.kind == DeclarationKind.CONSTRUCTOR }
        assertNull(scene.importPath)
        val platform = surface.single { it.qualifiedName == "Preview.platform" }
        assertEquals("Preview.platform", platform.invocation)
        assertNull(platform.importPath)
        val snippets =
            TemplateInputs()
                .entries(surface.filter { it.kind == DeclarationKind.FUNCTION })
                .associate { it.declaration.qualifiedName to it.insertion.text }
        assertEquals("measure(${'$'}{1:listener})", snippets["measure"])
        assertEquals("title(${'$'}{1:build})", snippets["title"])
        assertEquals("pipeline { ${'$'}{1:configure} }", snippets["pipeline"])
        assertEquals("layout { ${'$'}{1:configure} }", snippets["layout"])
    }

    @Test
    fun reportsInvalidKotlinSourceWithTheFileNameAndParserError() {
        val error = assertThrows<IllegalArgumentException> { read("fun pipeline( =") }
        val message = error.message.orEmpty()
        val prefix = "Cannot read Sarga authoring declarations in Preview.kt: "
        assertTrue(message.startsWith(prefix))
        assertTrue(message.removePrefix(prefix).isNotBlank())
    }

    @Test
    fun reportsMissingTypesOnPublicParameters() {
        val error = assertThrows<IllegalArgumentException> { read("fun preview(platform) {}") }

        assertEquals("Sarga authoring parameter 'platform' needs a type in Preview.kt.", error.message)
    }

    @Test
    fun skipsNamelessDeclarationsWhenExtractingExportedSyntax() {
        val surface =
            read(
                """
                fun (platform: Int): Int = platform
                fun preview(platform: Int): Int = platform
                """,
            )

        assertEquals(listOf("preview"), surface.map(PublicDeclaration::invocation))
    }

    @Test
    fun escapesSnippetDelimitersInAQuotedKotlinParameter() {
        val name = "stage\$}"
        val declaration = read("fun pipeline(`$name`: String): String = `$name`").single()
        val entry = TemplateInputs().entries(listOf(declaration)).single()
        val catalogue =
            DialectCatalogue(
                CatalogueDialect.KOTLIN,
                listOf(entry),
                HighlightingGrammarGenerator().generate(CatalogueDialect.KOTLIN),
            )

        assertEquals("""pipeline(${'$'}{1:stage\${'$'}\}})""", entry.insertion.text)
        assertEquals(listOf(TemplatePlaceholder(1, name)), entry.insertion.placeholders)
        CatalogueValidator().validate(catalogue, listOf(declaration))
    }

    private val previewSource =
        """
        package studio.preview

        enum class Role { CLIENT, SERVER }
        annotation class PreviewOnly
        interface Toolchain
        sealed class Target
        abstract class Platform

        class Preview private constructor(val label: String, private val mode: String) {
            constructor(platform: Int) : this(platform.toString(), "editor")
            protected fun staged() = mode
            internal fun internalProfile() = mode
            inner class Camera(val name: String)
        }

        class Standalone {
            constructor(platform: String)
        }

        @Suppress("unused")
        @Deprecated("Use open")
        fun browse() {}

        @Deprecated("Removed", level = DeprecationLevel.HIDDEN)
        fun obsolete() {}

        @Deprecated("Used as a warning", level = DeprecationLevel.WARNING)
        fun inspect() {}
        """

    private fun read(source: String): List<PublicDeclaration> =
        KotlinAuthoringReader().use { reader ->
            reader.read(":studio.preview", Path.of("Preview.kt"), source.trimIndent())
        }
}
