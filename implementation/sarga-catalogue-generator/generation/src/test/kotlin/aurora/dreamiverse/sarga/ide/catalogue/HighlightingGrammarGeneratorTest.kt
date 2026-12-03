package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class HighlightingGrammarGeneratorTest {
    @TempDir
    lateinit var resources: Path

    private val generator = HighlightingGrammarGenerator()

    @Test
    fun `highlights Kotlin declarations strings and comments using the generated grammar`() {
        val generated = generator.generate(CatalogueDialect.KOTLIN)
        val grammar = loadTextMateGrammar(generated.payload)
        val line = "val workflow = pipeline(\"example.review\", 1) { // review output"
        val tokens = grammar.tokenizeLine(line).tokens

        assertEquals("source.sarga.kotlin", grammar.scopeName)
        assertFalse(generated.payload.has("fileTypes"))
        assertTrue(tokens.any { it.startIndex == 0 && "storage.type.kotlin" in it.scopes })
        assertTrue(tokens.any { "string.quoted.double.kotlin" in it.scopes })
        assertTrue(tokens.any { "comment.line.double-slash.kotlin" in it.scopes })
        assertTrue(tokens.none { "source.sarga.java" in it.scopes })
    }

    @Test
    fun `keeps Java text block state and Java method invocation scopes`() {
        val generated = generator.generate(CatalogueDialect.JAVA)
        val grammar = loadTextMateGrammar(generated.payload)
        val open = grammar.tokenizeLine("String example = \"\"\"")
        val content = grammar.tokenizeLine("    Example text block", open.ruleStack, Duration.ofSeconds(2))
        val close = grammar.tokenizeLine("    \"\"\";", content.ruleStack, Duration.ofSeconds(2))
        val invocation = grammar.tokenizeLine("pipeline.build();", close.ruleStack, Duration.ofSeconds(2))

        assertEquals("source.sarga.java", grammar.scopeName)
        assertTrue(content.tokens.any { "string.quoted.triple.java" in it.scopes })
        assertTrue(invocation.tokens.any { it.scopes.any { scope -> scope.startsWith("entity.name.function") } })
        assertFalse(invocation.tokens.any { "string.quoted.triple.java" in it.scopes })
        assertTrue(invocation.tokens.none { "source.sarga.kotlin" in it.scopes })
    }

    @Test
    fun `records pinned inputs and generates stable grammar objects`() {
        CatalogueDialect.entries.forEach { dialect ->
            val first = generator.generate(dialect)
            val second = generator.generate(dialect)

            assertEquals(first, second)
            assertTrue(first.inputOrigin.startsWith("https://github.com/"))
            assertTrue(first.inputDigest.matches(Regex("[0-9a-f]{64}")))
        }
    }

    @Test
    fun rewritesQualifiedRepositoryReferencesAndPreservesLocalIncludes() {
        val source =
            """
            {
              "scopeName": "source.preview",
              "patterns": [{"include": "source.preview#declarations"}, {"include": "#comment"}],
              "repository": {
                "declarations": {"match": "\\bval\\b", "name": "storage.type.preview"},
                "comment": {"match": "//.*$", "name": "comment.line.preview"}
              }
            }
            """.trimIndent()
        writeInputs(source)

        val generated = generateFromFixture()
        val scopes = loadTextMateGrammar(generated.payload).tokenizeLine("val scene = render() // inspect").tokens

        assertEquals("source.sarga.kotlin#declarations", generated.payload.at("/patterns/0/include").asText())
        assertEquals("#comment", generated.payload.at("/patterns/1/include").asText())
        assertTrue(scopes.any { "storage.type.preview" in it.scopes })
        assertTrue(scopes.any { "comment.line.preview" in it.scopes })
    }

    @Test
    fun preservesTextMateRecursionThroughSelfAndBase() {
        val source =
            """
            {
              "scopeName": "source.preview",
              "patterns": [{"include": "#braces"}],
              "repository": {
                "braces": {
                  "begin": "\\{",
                  "end": "\\}",
                  "name": "meta.block.preview",
                  "patterns": [{"include": "${'$'}self"}]
                },
                "baseRule": {"include": "${'$'}base"},
                "sourceRule": {"include": "source.preview"}
              }
            }
            """.trimIndent()
        writeInputs(source)

        val generated = generateFromFixture()
        val grammar = loadTextMateGrammar(generated.payload)
        val tokens = grammar.tokenizeLine("{ { } }").tokens
        val blockScopes = tokens.maxOf { token -> token.scopes.count { it == "meta.block.preview" } }

        assertEquals(2, blockScopes)
        assertEquals("${'$'}base", generated.payload.at("/repository/baseRule/include").asText())
        assertEquals("source.sarga.kotlin", generated.payload.at("/repository/sourceRule/include").asText())
    }

    @Test
    fun rejectsMissingAndChangedPinnedInputs() {
        val grammar = writeInputs("""{"scopeName":"source.preview","patterns":[]}""")
        Files.writeString(grammar, """{"scopeName":"source.preview","patterns":[],"name":"Modified by hand"}""")
        val changed = assertThrows<IllegalArgumentException> { generateFromFixture() }
        assertEquals("Unexpected digest for the kotlin TextMate input.", changed.message)

        Files.delete(grammar)
        val missing = assertThrows<IllegalStateException> { generateFromFixture() }
        assertEquals("Missing pinned grammar input: preview.tmLanguage.json", missing.message)
    }

    @Test
    fun rejectsUnexpectedGrammarRootsAndScopes() {
        for (source in listOf("[]", """{"scopeName":"source.unrelated"}""")) {
            writeInputs(source)
            val error = assertThrows<IllegalArgumentException> { generateFromFixture() }
            assertEquals("Expected the kotlin TextMate input to use scope source.preview.", error.message)
        }
    }

    @Test
    fun rejectsIncludesThatCannotResolveInThePublishedGrammar() {
        val invalidIncludes =
            mapOf(
                "source.unbundled" to "Unresolved TextMate grammar include: source.unbundled",
                "#missing" to "Unknown TextMate rule: #missing",
                "source.preview#missing" to "Unknown TextMate rule: source.sarga.kotlin#missing",
            )
        for ((reference, diagnostic) in invalidIncludes) {
            writeInputs("""{"scopeName":"source.preview","patterns":[{"include":"$reference"}]}""")
            val error = assertThrows<IllegalArgumentException> { generateFromFixture() }
            assertEquals(diagnostic, error.message)
        }
    }

    @Test
    fun reportsWhenTextMateCannotFinishWithinTheHighlightingBudget() {
        val grammar = generator.generate(CatalogueDialect.KOTLIN)
        val patterns = grammar.payload.withArray("patterns")
        val ruleCount = 5_000
        repeat(ruleCount) { index ->
            patterns
                .insertObject(0)
                .put("match", "\\bfixtureRule$index\\b")
                .put("name", "keyword.other.preview")
        }
        val catalogue = DialectCatalogue(CatalogueDialect.KOTLIN, emptyList(), grammar)
        val limited = CatalogueValidator(Duration.ofMillis(1))

        val error = assertThrows<IllegalArgumentException> { limited.validate(catalogue, emptyList()) }

        assertEquals("Timed out tokenizing representative kotlin source.", error.message)
    }

    private fun writeInputs(source: String): Path {
        val directory = Files.createDirectories(resources.resolve("grammars"))
        val grammar = Files.writeString(directory.resolve("preview.tmLanguage.json"), source)
        val manifest = ObjectMapper().createObjectNode()
        manifest
            .putObject("kotlin")
            .put("resource", grammar.fileName.toString())
            .put("sha256", sha256(Files.readAllBytes(grammar)))
            .put("scope", "source.preview")
            .put("origin", "Local TextMate test fixture")
        Files.writeString(directory.resolve("grammar-inputs.json"), manifest.toString())
        return grammar
    }

    private fun generateFromFixture(): HighlightingGrammar =
        URLClassLoader(arrayOf(resources.toUri().toURL()), null).use {
            HighlightingGrammarGenerator(it).generate(CatalogueDialect.KOTLIN)
        }
}
