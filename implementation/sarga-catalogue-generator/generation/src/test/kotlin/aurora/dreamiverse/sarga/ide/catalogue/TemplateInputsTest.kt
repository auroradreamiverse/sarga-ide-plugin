package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TemplateInputsTest {
    private val source =
        PublicDeclaration(
            module = ":libraries.blender.scene",
            dialect = CatalogueDialect.KOTLIN,
            qualifiedName = "studio.preview.sceneRecipe",
            kind = DeclarationKind.FUNCTION,
            invocation = "sceneRecipe",
            importPath = "studio.preview.sceneRecipe",
            receiver = null,
            parameters =
                listOf(
                    ParameterSyntax("id", "String"),
                    ParameterSyntax("version", "Int"),
                    ParameterSyntax("block", "SceneRecipeBuilder.() -> Unit", lambdaBody = true),
                ),
        )

    @Test
    fun `creates the sceneRecipe entry with a trailing block and ordered placeholders`() {
        val result = TemplateInputs().entries(listOf(source)).single()

        assertEquals("sceneRecipe(\${1:id}, \${2:version}) { \${3:block} }", result.insertion.text)
        assertEquals(listOf(source.qualifiedName), result.insertion.imports)
        assertEquals(
            listOf(TemplatePlaceholder(1, "id"), TemplatePlaceholder(2, "version"), TemplatePlaceholder(3, "block")),
            result.insertion.placeholders,
        )
    }

    @Test
    fun `names required arguments after skipped optional arguments`() {
        val shape =
            source.copy(
                parameters =
                    listOf(
                        ParameterSyntax("id", "String"),
                        ParameterSyntax("version", "Int", hasDefault = true),
                        ParameterSyntax("inputs", "SceneInputs"),
                    ),
            )

        assertEquals(
            "sceneRecipe(\${1:id}, inputs = \${2:inputs})",
            TemplateInputs()
                .entries(listOf(shape))
                .single()
                .insertion.text,
        )
    }

    @Test
    fun `rejects a template for an unknown declaration`() {
        assertThrows<IllegalArgumentException> {
            TemplateInputs().entries(
                listOf(source),
                mapOf("sceneRecipe.old" to CompletionInsertion("", emptyList(), emptyList())),
            )
        }
    }
}
