package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.core.JsonParseException
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class CatalogueCommandIntegrationTest {
    private val processTimeoutSeconds = 15L

    @TempDir
    lateinit var workspace: Path

    @Test
    fun commandWritesReviewedSceneOverrideAndBothDialects() {
        val input = workspace.resolve("sarga")
        val revision = commitPreviewModule(input)
        val checkout = SargaCheckout.open(input, revision)
        val declaration =
            PublicSyntaxReader()
                .read(
                    checkout,
                ).single { it.qualifiedName == "studio.preview.previewScene" }
        val proposed = TemplateInputs().entries(listOf(declaration)).single().insertion
        val insertion = proposed.copy(text = proposed.text.replace("previewScene(", "previewScene(name = "))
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
        val extras = arrayOf(input.toString(), revision, output.toString(), templates.toString(), "unexpected")
        val tooMany = assertThrows<IllegalArgumentException> { CatalogueGenerator.main(extras) }
        assertEquals(arguments.message, tooMany.message)
        assertFalse(Files.exists(output))
    }

    @Test
    fun commandRejectsFingerprintInputForCheckoutWithoutPublisher() {
        val input = workspace.resolve("sarga")
        val revision = commitPreviewModule(input)
        val output = workspace.resolve("rejected")
        val fingerprints = workspace.resolve("fingerprints.json")
        val error =
            assertThrows<IllegalArgumentException> {
                CatalogueGenerator.main(
                    arrayOf(input.toString(), revision, output.toString(), "--fingerprints=$fingerprints"),
                )
            }
        assertEquals("This Sarga revision has no public authoring fingerprint publisher.", error.message)
        assertFalse(Files.exists(output))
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
                """{"text":"previewScene()","imports":"studio.preview.previewScene","placeholders":[]}""",
                """{"text":"previewScene()","imports":[false],"placeholders":[]}""",
                """{"text":"previewScene()","imports":[],"placeholders":{}}""",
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
            Files.writeString(
                templateFile,
                """{"$id":{"text":"previewScene()","imports":[],"placeholders":[$invalid]}}""",
            )
            val error = assertThrows<IllegalArgumentException> { CatalogueGenerator.main(arguments) }
            assertEquals("Invalid completion placeholder for $id.", error.message)
            assertFalse(Files.exists(output))
        }
    }

    @Test
    fun commandWithNoOverridesUsesTheDefaultSceneTemplate() {
        val input = workspace.resolve("sarga")
        val revision = commitPreviewModule(input)
        val output = workspace.resolve("bundle")

        CatalogueGenerator.main(arrayOf(input.toString(), revision, output.toString()))

        val kotlin = ObjectMapper().readTree(output.resolve("catalogue-kotlin.json").toFile())
        assertTrue(kotlin.at("/completion/strings").any { it.asText() == "previewScene(\${1:name})" })
        val scene = kotlin.at("/completion/modules/0/entries").single { it[1].asText() == "previewScene" }
        val parameters = kotlin.at("/completion/parameters")[scene[4].intValue()]
        assertEquals(listOf("name", "version", "layers"), parameters.map { it[0].asText() })
        assertEquals(listOf(0, 1, 2), parameters.map { it[2].intValue() })
        val java = ObjectMapper().readTree(output.resolve("catalogue-java.json").toFile())
        val shortcuts =
            java
                .at("/completion/modules/0/entries")
                .filter { it[1].asText() == "PreviewShortcut" }
        assertEquals(setOf("constructor", "type"), shortcuts.map { it[2].asText() }.toSet())
        val importsColumn = java.at("/completion/columns").indexOfFirst { it.asText() == "imports" }
        assertTrue(importsColumn >= 0)
        assertTrue(shortcuts.all { it[0].isNull && it[importsColumn].isNull })
    }

    @Test
    fun reportsCommittedSourcesThatGitCannotEnumerate() {
        val input = workspace.resolve("sarga")
        val revision = commitPreviewModule(input)
        val tree = catalogueGit(input, "rev-parse", "HEAD^{tree}")
        val objectFile = input.resolve(".git/objects").resolve(tree.take(2)).resolve(tree.drop(2))
        Files.delete(objectFile)
        val output = workspace.resolve("bundle")

        val error =
            assertThrows<IllegalStateException> {
                CatalogueGenerator.main(arrayOf(input.toString(), revision, output.toString()))
            }

        assertTrue(error.message.orEmpty().startsWith("Cannot enumerate files at Sarga revision $revision:"))
        assertFalse(Files.exists(output))
    }

    @Test
    fun commandReportsMissingJdkCompilerBeforePublishing() {
        val input = workspace.resolve("sarga")
        val revision = commitPreviewModule(input)
        val output = workspace.resolve("bundle")
        val log = workspace.resolve("restricted-java.log")
        val javaHome = Path.of(System.getProperty("java.home"))
        val modules =
            listOf(
                "java.base",
                "java.compiler",
                "java.desktop",
                "java.instrument",
                "java.logging",
                "java.management",
                "java.xml",
                "jdk.unsupported",
                "jdk.zipfs",
            )
        val coverage =
            ManagementFactory.getRuntimeMXBean().inputArguments.filter {
                it.startsWith("-javaagent:") && "jacocoagent.jar" in it
            }
        val command =
            listOf(javaHome.resolve("bin/java").toString()) + coverage +
                listOf(
                    "--limit-modules=${modules.joinToString(",")}",
                    "-cp",
                    System.getProperty("sarga.catalogue.runtimeClasspath"),
                    CatalogueGenerator::class.java.name,
                    input.toString(),
                    revision,
                    output.toString(),
                )
        val generator =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start()
        try {
            assertTrue(
                generator.waitFor(processTimeoutSeconds, TimeUnit.SECONDS),
                "Catalogue generation process timed out.",
            )
            val diagnostic = Files.readString(log)
            assertEquals(1, generator.exitValue(), diagnostic)
            assertTrue(diagnostic.contains("Java catalogue generation requires a JDK."), diagnostic)
            assertFalse(Files.exists(output))
        } finally {
            generator.destroyForcibly()
        }
    }

    private fun commitPreviewModule(directory: Path): String {
        val gradle = Files.createDirectories(directory.resolve("gradle"))
        Files.writeString(
            gradle.resolve("product-modules.json"),
            """
            {
              "schemaVersion": 1,
              "modules": [{"project": ":libraries.blender.scene", "directory": "scene", "authorApi": true}]
            }
            """.trimIndent(),
        )
        val module = directory.resolve("scene/src/main")
        val kotlin = Files.createDirectories(module.resolve("kotlin/studio/preview"))
        val java = Files.createDirectories(module.resolve("java/studio/preview"))
        Files.writeString(
            kotlin.resolve("Preview.kt"),
            """
            package studio.preview
            fun previewScene(name: String, version: Int = 1, vararg layers: String): String = name
            """.trimIndent(),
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
        Files.writeString(module.resolve("java/PreviewShortcut.java"), "public final class PreviewShortcut {}")
        return commitCatalogueFixture(directory)
    }
}
