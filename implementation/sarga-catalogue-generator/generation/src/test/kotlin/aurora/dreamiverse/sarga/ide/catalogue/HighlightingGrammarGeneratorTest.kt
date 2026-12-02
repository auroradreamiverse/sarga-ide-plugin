package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

class HighlightingGrammarGeneratorTest {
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
}
