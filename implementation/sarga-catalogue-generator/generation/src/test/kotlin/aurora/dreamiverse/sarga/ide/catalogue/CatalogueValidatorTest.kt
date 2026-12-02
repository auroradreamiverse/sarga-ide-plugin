package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CatalogueValidatorTest {
    private val validator = CatalogueValidator()
    private val pipeline = PublicDeclaration(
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
    private val rendered = TemplateInputs().entries(listOf(pipeline)).single()
    private val kotlin = DialectCatalogue(
        CatalogueDialect.KOTLIN,
        listOf(rendered),
        HighlightingGrammarGenerator().generate(CatalogueDialect.KOTLIN),
    )

    @Test
    fun `validates a pipeline completion and a separate empty Java authoring catalogue`() {
        validator.validate(kotlin, listOf(pipeline))

        val java = DialectCatalogue(
            CatalogueDialect.JAVA,
            emptyList(),
            HighlightingGrammarGenerator().generate(CatalogueDialect.JAVA),
        )
        validator.validate(java, listOf(pipeline))
    }

    @Test
    fun `rejects duplicate entries and missing public declaration coverage`() {
        val duplicate = assertThrows<IllegalArgumentException> {
            validator.validate(kotlin.copy(entries = listOf(rendered, rendered)), listOf(pipeline))
        }
        val missing = assertThrows<IllegalArgumentException> {
            validator.validate(kotlin.copy(entries = emptyList()), listOf(pipeline))
        }

        assertTrue(duplicate.message.orEmpty().contains("Duplicate"))
        assertTrue(missing.message.orEmpty().contains(pipeline.id))
    }

    @Test
    fun `rejects a completion that omits its required import or changes the public argument list`() {
        val missingImport = rendered.copy(insertion = rendered.insertion.copy(imports = emptyList()))
        val wrongSignature = rendered.copy(declaration = pipeline.copy(parameters = pipeline.parameters.dropLast(1)))

        assertTrue(failure(missingImport).contains("imports"))
        assertTrue(failure(wrongSignature).contains("admitted declaration"))
    }

    @Test
    fun `rejects modified placeholder metadata and the wrong dialect grammar`() {
        val wrongPlaceholders = rendered.copy(insertion = rendered.insertion.copy(placeholders = emptyList()))
        assertTrue(failure(wrongPlaceholders).contains("placeholders"))

        val wrongGrammar = HighlightingGrammarGenerator().generate(CatalogueDialect.JAVA)
        val error = assertThrows<IllegalArgumentException> {
            validator.validate(kotlin.copy(highlighting = wrongGrammar), listOf(pipeline))
        }
        assertTrue(error.message.orEmpty().contains("wrong kotlin scope"))
    }

    private fun failure(entry: CompletionEntry): String =
        assertThrows<IllegalArgumentException> { validator.validate(kotlin.copy(entries = listOf(entry)), listOf(pipeline)) }
            .message.orEmpty()
}
