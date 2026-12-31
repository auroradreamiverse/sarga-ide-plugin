package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class PublicSyntaxReaderIntegrationTest {
    @TempDir
    lateinit var workspace: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun collectsAdmittedBlenderAndUnrealSyntaxForBothDialects() {
        val root = Path.of(System.getenv("SARGA_REFERENCE_CHECKOUT"))
        val checkout = SargaCheckout.open(root, System.getenv("SARGA_REFERENCE_REVISION"))
        val declarations = PublicSyntaxReader().read(checkout)
        val worldApi = "aurora.dreamiverse.sarga.authoring.unreal.core.UnrealWorldApi"
        val createMap = declarations.single { it.qualifiedName == "$worldApi.createMap" }

        assertEquals(":authoring.unreal.core", createMap.module)
        assertEquals(CatalogueDialect.KOTLIN, createMap.dialect)
        assertEquals(worldApi, createMap.receiver)
        assertEquals(listOf("spec", "source", "after"), createMap.parameters.map(ParameterSyntax::name))
        assertTrue(createMap.parameters.last().hasDefault)
        val mapEntry = TemplateInputs().entries(listOf(createMap)).single()
        assertTrue(mapEntry.insertion.imports.isEmpty())
        assertEquals("createMap(\${1:spec}, \${2:source})", mapEntry.insertion.text)

        val frameRange = declarations.single { it.invocation == "blenderSceneFrameRangeSpec" }
        assertEquals(":libraries.blender.scene", frameRange.module)
        assertEquals(CatalogueDialect.KOTLIN, frameRange.dialect)
        assertEquals(
            listOf(frameRange.qualifiedName),
            TemplateInputs()
                .entries(listOf(frameRange))
                .single()
                .insertion.imports,
        )

        val javaWorlds =
            declarations.single {
                it.qualifiedName == "aurora.dreamiverse.sarga.authoring.unreal.java.UnrealJavaAuthoring.worlds"
            }
        assertEquals(":authoring.unreal.java", javaWorlds.module)
        assertEquals(CatalogueDialect.JAVA, javaWorlds.dialect)
        assertEquals("UnrealWorldApi", javaWorlds.returnType)
        val stockCheck =
            "aurora.dreamiverse.sarga.libraries.blender.artwork.geometry.analysis.model.StockNativeCheck"
        val receivers =
            setOf(
                "$stockCheck.Companion",
                "$stockCheck.FlatCornerAgreement.Companion",
                "$stockCheck.NativeApexWithin.Companion",
            )
        val stockRows =
            declarations.filter {
                it.qualifiedName ==
                    "aurora.dreamiverse.sarga.libraries.blender.artwork.geometry.analysis.authoring.rows" &&
                    it.receiver in receivers
            }
        assertEquals(receivers.size * 2, stockRows.map(PublicDeclaration::id).distinct().size)
        assertEquals(receivers, stockRows.map { it.receiver }.toSet())

        assertFalse(declarations.any { it.module in setOf(":cli.core", ":libraries.pipeline") })
        assertFalse(declarations.any { "PipelineDocumentBuilder" in it.qualifiedName })
    }

    @Test
    fun onlyReadsTrackedAuthorApiSourcesFromTheDeclaredSourceRoots() {
        val metadata =
            """
            {
              "schemaVersion": 1,
              "modules": [
                {"project": ":assets", "directory": "assets", "authorApi": true},
                {"project": ":runtime", "directory": "runtime", "authorApi": false}
              ]
            }
            """.trimIndent()
        val checkout =
            product(
                metadata,
                mapOf(
                    "assets/src/main/kotlin/studio/Scene.kt" to "package studio\nfun scene(): String = \"Input\"",
                    "assets/src/main/java/studio/Scene.java" to "package studio; public class Scene {}",
                    "assets/src/main/kotlin/Directions.txt" to "fun internalNotes() {}",
                    "assets/src/main/java/Template.txt" to "public class InternalTemplate {}",
                    "assets/src/test/kotlin/SceneTest.kt" to "fun testScene() {}",
                    "runtime/src/main/kotlin/Renderer.kt" to "fun startInternalRenderer() {}",
                ),
            )

        val entries = PublicSyntaxReader().read(checkout)

        assertEquals(setOf("studio.scene", "studio.Scene"), entries.map { it.qualifiedName }.toSet())
        assertEquals(setOf(CatalogueDialect.KOTLIN, CatalogueDialect.JAVA), entries.map { it.dialect }.toSet())
        assertEquals(setOf(":assets"), entries.map { it.module }.toSet())
        assertEquals(
            setOf(DeclarationKind.TYPE, DeclarationKind.CONSTRUCTOR),
            entries.filter { it.dialect == CatalogueDialect.JAVA }.map { it.kind }.toSet(),
        )
    }

    @Test
    fun rejectsUnsupportedProductMetadata() {
        val invalidManifests =
            mapOf(
                """{"schemaVersion":2,"modules":[]}""" to "Unsupported Sarga product module schema",
                """{"schemaVersion":1,"modules":{}}""" to "Sarga product metadata must list its modules",
                manifest("assets", "assets") to "Invalid Sarga author module",
                manifest(":assets", "/outside") to "Invalid Sarga author module",
                manifest(":assets", "nested/../assets") to "Invalid Sarga author module",
                manifest(":assets", "../outside") to "Invalid Sarga author module",
                manifest("", "assets") to "Missing project",
                """{"schemaVersion":1,"modules":[{"project":":assets","authorApi":true}]}""" to "Missing directory",
            )
        for ((content, diagnostic) in invalidManifests) {
            val checkout = product(content)
            val error = assertThrows<IllegalArgumentException> { PublicSyntaxReader().read(checkout) }
            assertTrue(error.message.orEmpty().contains(diagnostic), error.message)
        }
    }

    private fun manifest(
        project: String,
        directory: String,
    ): String =
        """
        {"schemaVersion":1,"modules":[{"project":"$project","directory":"$directory","authorApi":true}]}
        """.trimIndent()

    private fun product(
        metadata: String,
        sources: Map<String, String> = emptyMap(),
    ): SargaCheckout {
        val checkout = Files.createTempDirectory(workspace, "product-")
        for ((relativePath, content) in sources + ("gradle/product-modules.json" to metadata)) {
            val file = checkout.resolve(relativePath)
            Files.createDirectories(file.parent)
            Files.writeString(file, content)
        }
        return SargaCheckout.open(checkout, commitCatalogueFixture(checkout))
    }
}
