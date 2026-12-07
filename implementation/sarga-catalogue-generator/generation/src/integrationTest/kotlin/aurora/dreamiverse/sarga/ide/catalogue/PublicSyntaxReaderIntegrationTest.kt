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
    fun `collects real orchestration syntax and scopes builder completions`() {
        val root = Path.of(System.getenv("SARGA_REFERENCE_CHECKOUT"))
        val checkout = SargaCheckout.open(root, System.getenv("SARGA_REFERENCE_REVISION"))
        val declarations = PublicSyntaxReader().read(checkout)
        val pipelinePackage = "aurora.dreamiverse.sarga.orchestration.pipeline.source.authoring"
        val pipeline = declarations.single { it.qualifiedName == "$pipelinePackage.pipeline" }
        val builder = "$pipelinePackage.PipelineDocumentBuilder"
        val members = declarations.filter { it.receiver == builder }

        assertEquals(":orchestration.pipeline", pipeline.module)
        assertEquals(listOf("id", "version", "block"), pipeline.parameters.map(ParameterSyntax::name))
        assertEquals(CatalogueDialect.KOTLIN, pipeline.dialect)
        assertTrue(declarations.any { it.module == ":orchestration.contracts" })
        assertTrue(declarations.any { it.module == ":orchestration.core" })
        assertTrue(declarations.any { it.module == ":execution.blender.presentation" })
        assertFalse(declarations.any { it.module == ":cli.core" })
        val javaWorlds =
            declarations.single {
                it.qualifiedName == "aurora.dreamiverse.sarga.authoring.unreal.java.UnrealJavaAuthoring.worlds"
            }
        assertEquals(":authoring.unreal.java", javaWorlds.module)
        assertEquals(CatalogueDialect.JAVA, javaWorlds.dialect)
        assertEquals("UnrealWorldApi", javaWorlds.returnType)

        val steps = members.filter { it.qualifiedName == "$builder.step" }
        assertEquals(3, steps.map { it.id }.distinct().size)
        assertEquals(
            listOf("PipelineStep"),
            steps.single { it.parameters.map(ParameterSyntax::name) == listOf("value") }
                .parameters.map(ParameterSyntax::type),
        )
        val outputs = members.filter { it.qualifiedName == "$builder.output" }
        assertEquals(6, outputs.map { it.id }.distinct().size)
        assertEquals(
            setOf("PipelineBinding", "PipelineDeclarationValue"),
            outputs
                .filter { it.parameters.last().type == "PipelineOutputPublication" }
                .map { it.parameters[1].type }
                .toSet(),
        )
        assertTrue(members.any { it.qualifiedName == "$builder.input" })
        assertTrue(members.any { it.qualifiedName == "$builder.compose" })
        assertFalse(members.any { it.qualifiedName == "$builder.active" })

        val pipelineEntry = TemplateInputs().entries(listOf(pipeline)).single()
        assertEquals(listOf(pipeline.qualifiedName), pipelineEntry.insertion.imports)
        assertEquals("pipeline(\${1:id}, \${2:version}) { \${3:block} }", pipelineEntry.insertion.text)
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
