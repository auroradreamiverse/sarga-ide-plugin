package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.core.JsonParseException
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CatalogueCommandIntegrationTest {
    @TempDir
    lateinit var workspace: Path

    @Test
    fun commandWritesReviewedPipelineOverrideAndBothDialects() {
        val input = workspace.resolve("sarga")
        val revision = commitPreviewModule(input)
        val checkout = SargaCheckout.open(input, revision)
        val declaration = PublicSyntaxReader().read(checkout).single { it.qualifiedName == "studio.preview.pipeline" }
        val proposed = TemplateInputs().entries(listOf(declaration)).single().insertion
        val insertion = proposed.copy(text = proposed.text.replace("pipeline(", "pipeline(name = "))
        val templates = workspace.resolve("templates.json")
        val output = workspace.resolve("bundle")
        val json = ObjectMapper()
        Files.writeString(templates, json.writeValueAsString(mapOf(declaration.id to insertion)))

        CatalogueGenerator.main(arrayOf(input.toString(), revision, output.toString(), templates.toString()))

        val manifest = json.readTree(output.resolve("catalogue-manifest.json").toFile())
        assertEquals(revision, manifest.path("sourceRevision").asText())
        for (dialect in listOf("java", "kotlin")) {
            assertTrue(manifest.at("/dialects/$dialect/authoringAvailable").asBoolean())
        }
        val kotlin = json.readTree(output.resolve("catalogue-kotlin.json").toFile())
        assertTrue(kotlin.at("/completion/strings").any { it.asText() == insertion.text })
        val java = json.readTree(output.resolve("catalogue-java.json").toFile())
        assertTrue(java.at("/completion/strings").any { it.asText() == "studio.preview.PreviewProfile" })
        assertEquals("", catalogueGit(input, "status", "--porcelain"))
    }

    @Test
    fun commandRejectsConflictingOverridesBeforeMakingBundle() {
        val input = workspace.resolve("sarga")
        val revision = commitPreviewModule(input)
        val templates = workspace.resolve("duplicate.json")
        val output = workspace.resolve("rejected")
        Files.writeString(templates, """{"preview":{},"preview":{}}""")
        val duplicate =
            assertThrows<JsonParseException> {
                CatalogueGenerator.main(arrayOf(input.toString(), revision, output.toString(), templates.toString()))
            }
        assertTrue(duplicate.message.orEmpty().contains("Duplicate field 'preview'"))
        assertFalse(Files.exists(output))

        val arguments =
            assertThrows<IllegalArgumentException> {
                CatalogueGenerator.main(arrayOf(input.toString(), revision))
            }
        assertTrue(arguments.message.orEmpty().contains("output directory"))
    }

    @Test
    fun commandRejectsMalformedTemplateInputsBeforeWritingAnyFile() {
        val input = workspace.resolve("sarga")
        val revision = commitPreviewModule(input)
        val templateFile = workspace.resolve("templates.json")
        val output = workspace.resolve("rejected")
        Files.writeString(templateFile, "[]")
        val arguments = arrayOf(input.toString(), revision, output.toString(), templateFile.toString())
        val root = assertThrows<IllegalArgumentException> { CatalogueGenerator.main(arguments) }
        assertTrue(root.message.orEmpty().contains("object keyed by public declaration ID"))

        val id = "preview"
        val malformedTemplates =
            listOf(
                """{"text":false,"imports":[],"placeholders":[]}""",
                """{"text":"pipeline()","imports":"studio.preview.pipeline","placeholders":[]}""",
                """{"text":"pipeline()","imports":[false],"placeholders":[]}""",
                """{"text":"pipeline()","imports":[],"placeholders":{}}""",
            )
        for (invalid in malformedTemplates) {
            Files.writeString(templateFile, """{"$id":$invalid}""")
            val error = assertThrows<IllegalArgumentException> { CatalogueGenerator.main(arguments) }
            assertEquals("Invalid completion template for $id.", error.message)
            assertFalse(Files.exists(output))
        }

        val malformedPlaceholders =
            listOf(
                """{"index":1.5,"parameter":"name"}""",
                """{"index":2147483648,"parameter":"name"}""",
                """{"index":1,"parameter":false}""",
            )
        for (invalid in malformedPlaceholders) {
            Files.writeString(templateFile, """{"$id":{"text":"pipeline()","imports":[],"placeholders":[$invalid]}}""")
            val error = assertThrows<IllegalArgumentException> { CatalogueGenerator.main(arguments) }
            assertEquals("Invalid completion placeholder for $id.", error.message)
            assertFalse(Files.exists(output))
        }
    }

    @Test
    fun commandWithNoOverridesUsesTheDefaultPipelineTemplate() {
        val input = workspace.resolve("sarga")
        val revision = commitPreviewModule(input)
        val output = workspace.resolve("bundle")

        CatalogueGenerator.main(arrayOf(input.toString(), revision, output.toString()))

        val kotlin = ObjectMapper().readTree(output.resolve("catalogue-kotlin.json").toFile())
        assertTrue(kotlin.at("/completion/strings").any { it.asText() == "pipeline(\${1:name})" })
    }

    private fun commitPreviewModule(directory: Path): String {
        val gradle = Files.createDirectories(directory.resolve("gradle"))
        Files.writeString(
            gradle.resolve("product-modules.json"),
            """
            {
              "schemaVersion": 1,
              "modules": [{"project": ":orchestration.pipeline", "directory": "pipeline", "authorApi": true}]
            }
            """.trimIndent(),
        )
        val module = directory.resolve("pipeline/src/main")
        val kotlin = Files.createDirectories(module.resolve("kotlin/studio/preview"))
        val java = Files.createDirectories(module.resolve("java/studio/preview"))
        Files.writeString(
            kotlin.resolve("Preview.kt"),
            "package studio.preview\nfun pipeline(name: String): String = name\n",
        )
        Files.writeString(
            java.resolve("PreviewProfile.java"),
            """
            package studio.preview;
            public final class PreviewProfile {
                public PreviewProfile(String profile) {}
            }
            """.trimIndent(),
        )
        return commitCatalogueFixture(directory)
    }
}
