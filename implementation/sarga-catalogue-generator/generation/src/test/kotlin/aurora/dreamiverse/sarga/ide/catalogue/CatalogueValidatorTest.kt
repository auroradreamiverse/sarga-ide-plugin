package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path

class CatalogueValidatorTest {
    private val validator = CatalogueValidator()
    private val sceneRecipe =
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
    private val rendered = TemplateInputs().entries(listOf(sceneRecipe)).single()
    private val kotlin =
        DialectCatalogue(
            CatalogueDialect.KOTLIN,
            listOf(rendered),
            HighlightingGrammarGenerator().generate(CatalogueDialect.KOTLIN),
        )

    @Test
    fun `validates a sceneRecipe completion and a separate empty Java authoring catalogue`() {
        validator.validate(kotlin, listOf(sceneRecipe))

        val java =
            DialectCatalogue(
                CatalogueDialect.JAVA,
                emptyList(),
                HighlightingGrammarGenerator().generate(CatalogueDialect.JAVA),
            )
        validator.validate(java, listOf(sceneRecipe))
    }

    @Test
    fun `rejects duplicate entries and missing public declaration coverage`() {
        val duplicate =
            assertThrows<IllegalArgumentException> {
                validator.validate(kotlin.copy(entries = listOf(rendered, rendered)), listOf(sceneRecipe))
            }
        val missing =
            assertThrows<IllegalArgumentException> {
                validator.validate(kotlin.copy(entries = emptyList()), listOf(sceneRecipe))
            }

        assertTrue(duplicate.message.orEmpty().contains("Duplicate"))
        assertTrue(missing.message.orEmpty().contains(sceneRecipe.id))
    }

    @Test
    fun `rejects a completion that omits its required import or changes the public argument list`() {
        val missingImport = rendered.copy(insertion = rendered.insertion.copy(imports = emptyList()))
        val wrongSignature =
            rendered.copy(
                declaration = sceneRecipe.copy(parameters = sceneRecipe.parameters.dropLast(1)),
            )

        assertTrue(failure(missingImport).contains("imports"))
        assertTrue(failure(wrongSignature).contains("admitted declaration"))
    }

    @Test
    fun `rejects modified placeholder metadata and the wrong dialect grammar`() {
        val wrongPlaceholders = rendered.copy(insertion = rendered.insertion.copy(placeholders = emptyList()))
        assertTrue(failure(wrongPlaceholders).contains("placeholders"))

        val wrongGrammar = HighlightingGrammarGenerator().generate(CatalogueDialect.JAVA)
        val error =
            assertThrows<IllegalArgumentException> {
                validator.validate(kotlin.copy(highlighting = wrongGrammar), listOf(sceneRecipe))
            }
        assertTrue(error.message.orEmpty().contains("wrong kotlin scope"))
    }

    @Test
    fun reportsRepeatedPublicIdentities() {
        val distinct = sceneRecipe.copy(qualifiedName = "studio.review.render")
        val error =
            assertThrows<IllegalArgumentException> {
                validator.validate(kotlin, listOf(sceneRecipe, distinct, sceneRecipe))
            }

        assertEquals("Repeated public declaration identities in kotlin: [${sceneRecipe.id}]", error.message)
    }

    @Test
    fun rejectsForeignAndDuplicateImportsInReviewedCompletions() {
        val existing = rendered.insertion.imports.single()
        val unadmitted =
            rendered.copy(
                insertion = rendered.insertion.copy(imports = listOf(existing, "studio.internal.run")),
            )
        val duplicate = rendered.copy(insertion = rendered.insertion.copy(imports = listOf(existing, existing)))

        assertTrue(failure(unadmitted).contains("unadmitted imports"))
        assertTrue(failure(duplicate).contains("duplicate"))
    }

    @Test
    fun rejectsReviewedSnippetsWithNonSequentialIndicesOrUnknownArguments() {
        val gap =
            rendered.insertion.copy(
                text = "sceneRecipe(\${3:id})",
                placeholders = listOf(TemplatePlaceholder(3, "id")),
            )
        val unknown =
            rendered.insertion.copy(
                text = "sceneRecipe(\${1:scene})",
                placeholders = listOf(TemplatePlaceholder(1, "scene")),
            )

        assertTrue(failure(rendered.copy(insertion = gap)).contains("placeholders"))
        assertTrue(failure(rendered.copy(insertion = unknown)).contains("placeholders"))
    }

    @Test
    fun validatesTrailingLambdaAndRejectsRenamedInvocation() {
        val review = sceneRecipe.copy(parameters = listOf(sceneRecipe.parameters.last()))
        val entry = TemplateInputs().entries(listOf(review)).single()
        val catalogue = kotlin.copy(entries = listOf(entry))
        assertEquals("sceneRecipe { \${1:block} }", entry.insertion.text)
        validator.validate(catalogue, listOf(review))

        val renamed = rendered.copy(insertion = rendered.insertion.copy(text = "privateSceneRecipe()"))
        assertTrue(failure(renamed).contains("does not match the invocation form"))
    }

    @Test
    fun rejectsKotlinBlockSyntaxInAReviewedJavaCompletion() {
        val source = "package studio; public class Preview { public static void open(Runnable task) {} }"
        val declarations = JavaAuthoringReader.read(":studio.preview", mapOf(Path.of("Preview.java") to source))
        val open = declarations.single { it.qualifiedName == "studio.Preview.open" }
        val override =
            CompletionInsertion(
                "Preview.open { \${1:task} }",
                listOf("studio.Preview"),
                listOf(TemplatePlaceholder(1, "task")),
            )
        val catalogue =
            DialectCatalogue(
                CatalogueDialect.JAVA,
                TemplateInputs().entries(declarations, mapOf(open.id to override)),
                HighlightingGrammarGenerator().generate(CatalogueDialect.JAVA),
            )

        val error = assertThrows<IllegalArgumentException> { validator.validate(catalogue, declarations) }

        assertEquals("Catalogue insertion does not match the invocation form: ${open.id}", error.message)
    }

    @Test
    fun rejectsGrammarsWithoutRequiredStringOrCommentScopes() {
        val json = ObjectMapper()
        val string = json.createObjectNode().put("name", "string.quoted.double.preview").put("match", "\"[^\"]*\"")
        val comment = json.createObjectNode().put("name", "comment.line.preview").put("match", "//.*$")
        for (incomplete in listOf(string, comment)) {
            val payload = json.createObjectNode().put("scopeName", "source.sarga.kotlin")
            payload.putArray("patterns").add(incomplete)
            val catalogue = kotlin.copy(highlighting = kotlin.highlighting.copy(payload = payload))

            val error = assertThrows<IllegalArgumentException> { validator.validate(catalogue, listOf(sceneRecipe)) }
            assertEquals("The kotlin TextMate grammar cannot tokenize representative source.", error.message)
        }
    }

    private fun failure(entry: CompletionEntry): String =
        assertThrows<IllegalArgumentException> {
            validator.validate(
                kotlin.copy(entries = listOf(entry)),
                listOf(sceneRecipe),
            )
        }.message
            .orEmpty()
}
