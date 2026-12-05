package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TemplateInputsTest {
    private val source = PublicDeclaration(
        module = ":orchestration.pipeline",
        dialect = CatalogueDialect.KOTLIN,
        qualifiedName = "aurora.dreamiverse.sarga.orchestration.pipeline.source.authoring.pipeline",
        kind = DeclarationKind.FUNCTION,
        invocation = "pipeline",
        importPath = "aurora.dreamiverse.sarga.orchestration.pipeline.source.authoring.pipeline",
        receiver = null,
        parameters = listOf(
            ParameterSyntax("id", "String"),
            ParameterSyntax("version", "Int"),
            ParameterSyntax("block", "PipelineDocumentBuilder.() -> Unit", lambdaBody = true),
        ),
    )

    @Test
    fun `creates the pipeline entry with a trailing block and ordered placeholders`() {
        val result = TemplateInputs().entries(listOf(source)).single()

        assertEquals("pipeline(\${1:id}, \${2:version}) { \${3:block} }", result.insertion.text)
        assertEquals(listOf(source.qualifiedName), result.insertion.imports)
        assertEquals(
            listOf(TemplatePlaceholder(1, "id"), TemplatePlaceholder(2, "version"), TemplatePlaceholder(3, "block")),
            result.insertion.placeholders,
        )
    }

    @Test
    fun `names required arguments after skipped optional arguments`() {
        val shape = source.copy(parameters = listOf(
            ParameterSyntax("id", "String"),
            ParameterSyntax("version", "Int", hasDefault = true),
            ParameterSyntax("inputs", "PipelineBindings"),
        ))

        assertEquals("pipeline(\${1:id}, inputs = \${2:inputs})", TemplateInputs().entries(listOf(shape)).single().insertion.text)
    }

    @Test
    fun `rejects a template for an unknown declaration`() {
        assertThrows<IllegalArgumentException> {
            TemplateInputs().entries(listOf(source), mapOf("pipeline.old" to CompletionInsertion("", emptyList(), emptyList())))
        }
    }
}
