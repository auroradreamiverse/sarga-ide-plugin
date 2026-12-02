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

@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
class CatalogueGeneratorIntegrationTest {
    @TempDir
    lateinit var directory: Path

    private val reference = Path.of(System.getenv("SARGA_REFERENCE_CHECKOUT"))
    private val revision = System.getenv("SARGA_REFERENCE_REVISION")

    @Test
    fun `generates byte stable completion and highlighting from a real Sarga checkout`() {
        val generator = CatalogueGenerator()
        val first = generator.generate(reference, revision, directory.resolve("first"))
        val second = generator.generate(reference, revision, directory.resolve("second"))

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
        assertTrue(pipeline.path("entries").any {
            it[1].asText() == "step" && strings[it[0].intValue()].asText() == builder
        })
        assertEquals("source.sarga.kotlin", kotlin.at("/highlighting/grammar/scopeName").asText())
    }

    @Test
    fun `rejects an output inside the input checkout`() {
        val error = assertThrows<IllegalArgumentException> {
            CatalogueGenerator().generate(reference, revision, reference.resolve("build/catalogue"))
        }

        assertTrue(error.message.orEmpty().contains("outside the Sarga checkout"))
    }
}
