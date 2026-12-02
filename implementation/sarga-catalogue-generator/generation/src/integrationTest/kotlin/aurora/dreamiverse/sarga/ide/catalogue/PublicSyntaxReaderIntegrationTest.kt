package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path

class PublicSyntaxReaderIntegrationTest {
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
        assertFalse(declarations.any { it.module == ":execution.blender.presentation" })

        assertEquals(2, members.filter { it.qualifiedName == "$builder.step" }.map { it.id }.distinct().size)
        assertEquals(5, members.filter { it.qualifiedName == "$builder.output" }.map { it.id }.distinct().size)
        assertTrue(members.any { it.qualifiedName == "$builder.input" })
        assertTrue(members.any { it.qualifiedName == "$builder.compose" })
        assertFalse(members.any { it.qualifiedName == "$builder.active" })

        val pipelineEntry = TemplateInputs().entries(listOf(pipeline)).single()
        assertEquals(listOf(pipeline.qualifiedName), pipelineEntry.insertion.imports)
        assertEquals("pipeline(\${1:id}, \${2:version}) { \${3:block} }", pipelineEntry.insertion.text)
    }
}
