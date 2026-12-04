package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
class CatalogueGeneratorIntegrationTest {
    @TempDir
    lateinit var directory: Path

    private val reference = Path.of(System.getenv("SARGA_REFERENCE_CHECKOUT"))
    private val revision = System.getenv("SARGA_REFERENCE_REVISION")
    private val fingerprints = System.getenv("SARGA_REFERENCE_AUTHORING_FINGERPRINTS")?.let(Path::of)

    @Test
    fun `generates byte stable completion and highlighting from a real Sarga checkout`() {
        val generator = CatalogueGenerator()
        val first = generator.generate(reference, revision, directory.resolve("first"), fingerprintsPath = fingerprints)
        val second =
            generator.generate(
                reference,
                revision,
                directory.resolve("second"),
                fingerprintsPath = fingerprints,
            )

        assertEquals(first.contentDigest, second.contentDigest)
        assertArrayEquals(Files.readAllBytes(first.manifest), Files.readAllBytes(second.manifest))
        for (dialect in CatalogueDialect.entries) {
            val bytes = Files.readAllBytes(first.dialectFiles.getValue(dialect))
            assertArrayEquals(bytes, Files.readAllBytes(second.dialectFiles.getValue(dialect)))
        }
        val kotlin = ObjectMapper().readTree(first.dialectFiles.getValue(CatalogueDialect.KOTLIN).toFile())
        val pipeline = kotlin.at("/completion/modules").single { it.path("id").asText() == ":orchestration.pipeline" }
        val strings = kotlin.at("/completion/strings")
        val builder = "aurora.dreamiverse.sarga.orchestration.pipeline.source.authoring.PipelineDocumentBuilder"
        assertTrue(
            pipeline.path("entries").any {
                it[1].asText() == "step" && strings[it[0].intValue()].asText() == builder
            },
        )
        assertEquals("source.sarga.kotlin", kotlin.at("/highlighting/grammar/scopeName").asText())
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_AUTHORING_FINGERPRINTS", matches = ".+")
    fun carriesTheExactPublicUnrealModuleFingerprintsIntoBothCatalogues() {
        val published = checkNotNull(fingerprints)
        val reader = ObjectMapper()
        val input = reader.readTree(published.toFile())
        val bundle =
            CatalogueGenerator().generate(
                reference,
                revision,
                directory.resolve("bundle"),
                fingerprintsPath = published,
            )
        for (dialect in CatalogueDialect.entries) {
            val module = input.path("modules").single { it.path("dialect").asText() == dialect.id }
            val catalogue = reader.readTree(bundle.dialectFiles.getValue(dialect).toFile())
            val export = catalogue.at("/completion/modules").single { it.path("id") == module.path("moduleId") }
            assertEquals(module.path("fingerprint"), export.path("exportFingerprint"))
        }
        val manifest = reader.readTree(bundle.manifest.toFile())
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(published))
        assertEquals(HexFormat.of().formatHex(digest), manifest.at("/inputDigests/publicAuthoring").asText())
    }

    @Test
    fun `rejects an output inside the input checkout`() {
        val error =
            assertThrows<IllegalArgumentException> {
                CatalogueGenerator().generate(reference, revision, reference.resolve("build/catalogue"))
            }

        assertTrue(error.message.orEmpty().contains("outside the Sarga checkout"))
    }
}
