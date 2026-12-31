package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class CatalogueBundleWriterTest {
    @TempDir
    lateinit var directory: Path

    private val reader = ObjectMapper()
    private val writer = CatalogueBundleWriter()
    private val provenance = CatalogueProvenance(
        "e1378f32e0e4f00198fbd9dddfecd724246dfb9c",
        "1.0.0",
        sha256("product modules".toByteArray()),
        sha256("{}".toByteArray()),
    )

    @Test
    fun `writes and reopens both dialect payloads with matching digests`() {
        val generator = HighlightingGrammarGenerator()
        val kotlin =
            DialectCatalogue(
                CatalogueDialect.KOTLIN,
                TemplateInputs().entries(listOf(worldCall("createMap", "spec"), worldCall("openMap", "packagePath"))),
                generator.generate(CatalogueDialect.KOTLIN),
            )
        val java = DialectCatalogue(CatalogueDialect.JAVA, emptyList(), generator.generate(CatalogueDialect.JAVA))

        val first = writer.write(listOf(kotlin, java), provenance, directory.resolve("first"))
        val second = writer.write(
            listOf(java, kotlin.copy(entries = kotlin.entries.reversed())),
            provenance,
            directory.resolve("second"),
        )

        assertEquals(first.contentDigest, second.contentDigest)
        assertArrayEquals(Files.readAllBytes(first.manifest), Files.readAllBytes(second.manifest))
        val manifest = reader.readTree(first.manifest.toFile())
        assertEquals(provenance.sourceRevision, manifest.path("sourceRevision").asText())
        assertEquals(2, manifest.path("schemaVersion").intValue())
        assertFalse(manifest.at("/dialects/java/authoringAvailable").asBoolean())
        for ((dialect, file) in first.dialectFiles) {
            val bytes = Files.readAllBytes(file)
            val catalogue = reader.readTree(bytes)
            assertArrayEquals(bytes, Files.readAllBytes(second.dialectFiles.getValue(dialect)))
            assertEquals(sha256(bytes), manifest.at("/dialects/${dialect.id}/sha256").asText())
            assertTrue(bytes.toString(Charsets.UTF_8).lines().size > 10)
            assertEquals("source.sarga.${dialect.id}", catalogue.at("/highlighting/grammar/scopeName").asText())
        }
        val payload = reader.readTree(first.dialectFiles.getValue(CatalogueDialect.KOTLIN).toFile())
        assertEquals(
            listOf("createMap", "openMap"),
            payload.at("/completion/modules/0/entries").map { it[1].asText() },
        )
        val input = payload.at("/completion/modules/0/entries/0")
        assertEquals(
            "aurora.dreamiverse.sarga.authoring.unreal.core.UnrealWorldApi",
            payload.at("/completion/strings")[input[0].intValue()].asText(),
        )
        assertEquals(
            "createMap(\${1:spec}, \${2:source})",
            payload.at("/completion/strings")[input[6].intValue()].asText(),
        )
    }

    @Test
    fun `rejects bundles with missing or repeated dialects`() {
        val kotlin = DialectCatalogue(
            CatalogueDialect.KOTLIN,
            emptyList(),
            HighlightingGrammarGenerator().generate(CatalogueDialect.KOTLIN),
        )
        for (invalid in listOf(listOf(kotlin), listOf(kotlin, kotlin))) {
            val destination = directory.resolve("invalid")
            val error = assertThrows<IllegalArgumentException> { writer.write(invalid, provenance, destination) }
            assertEquals("The bundle must contain exactly one Kotlin catalogue and one Java catalogue.", error.message)
            assertFalse(Files.exists(destination))
        }
    }

    @Test
    fun keepsExistingDataAndCleansScratchFilesWhenPublicationFails() {
        val blocked = Files.createDirectory(directory.resolve("catalogue-kotlin.json"))
        val existing = Files.writeString(blocked.resolve("local.txt"), "Keep this local file")
        val grammar = HighlightingGrammarGenerator()
        val catalogues = CatalogueDialect.entries.map { DialectCatalogue(it, emptyList(), grammar.generate(it)) }

        assertThrows<IOException> { writer.write(catalogues, provenance, directory) }

        assertEquals("Keep this local file", Files.readString(existing))
        assertFalse(Files.exists(directory.resolve("catalogue-manifest.json")))
        val actual = Files.list(directory).use { it.toList() }
        assertEquals(listOf(blocked), actual)
    }

    private fun worldCall(
        name: String,
        argument: String,
    ): PublicDeclaration {
        val receiver = "aurora.dreamiverse.sarga.authoring.unreal.core.UnrealWorldApi"
        return PublicDeclaration(
            module = ":authoring.unreal.core",
            dialect = CatalogueDialect.KOTLIN,
            qualifiedName = "$receiver.$name",
            kind = DeclarationKind.FUNCTION,
            invocation = name,
            importPath = null,
            receiver = receiver,
            parameters = listOf(ParameterSyntax(argument, "String"), ParameterSyntax("source", "SourceLocation")),
        )
    }
}
