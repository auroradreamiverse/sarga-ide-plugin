package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.eclipse.tm4e.core.grammar.IGrammar
import org.eclipse.tm4e.core.registry.IGrammarSource
import org.eclipse.tm4e.core.registry.Registry
import java.security.MessageDigest
import java.util.HexFormat

data class HighlightingGrammar(
    val payload: ObjectNode,
    val inputDigest: String,
    val inputOrigin: String,
)

/** Adapts the pinned dialect grammars for Sarga documents. */
class HighlightingGrammarGenerator internal constructor(
    private val resources: ClassLoader,
) {
    constructor() : this(HighlightingGrammarGenerator::class.java.classLoader)

    private val json = ObjectMapper()

    fun generate(dialect: CatalogueDialect): HighlightingGrammar {
        val inputs = json.readTree(resource("grammar-inputs.json"))
        val input = inputs.required(dialect.id)
        val bytes = resource(input.required("resource").asText())
        val digest = sha256(bytes)
        require(digest == input.required("sha256").asText()) {
            "Unexpected digest for the ${dialect.id} TextMate input."
        }
        val origin = input.required("origin").asText()
        val sourceScope = input.required("scope").asText()
        val payload = json.readTree(bytes)
        require(payload is ObjectNode && payload.path("scopeName").asText() == sourceScope) {
            "Expected the ${dialect.id} TextMate input to use scope $sourceScope."
        }
        val scope = "source.sarga.${dialect.id}"
        payload.put("name", "Sarga (${dialect.id})")
        payload.put("scopeName", scope)
        payload.remove("fileTypes")
        updateIncludes(payload, sourceScope, scope, emptySet())
        return HighlightingGrammar(payload, digest, origin)
    }

    private fun updateIncludes(
        element: JsonNode,
        oldScope: String,
        scope: String,
        inheritedRules: Set<String>,
    ) {
        if (element is ObjectNode) {
            val availableRules = inheritedRules + element.path("repository").propertyStream().map { it.key }.toList()
            if (element.has("include")) {
                val reference = element.path("include").asText()
                val updated = when {
                    reference == oldScope || reference.startsWith("$oldScope#") -> scope + reference.removePrefix(oldScope)
                    reference.startsWith("#") || reference == "\$self" || reference == "\$base" -> reference
                    else -> throw IllegalArgumentException("Unresolved TextMate grammar include: $reference")
                }
                val rule = updated.substringAfter('#', "")
                require(rule.isEmpty() || rule in availableRules) { "Unknown TextMate rule: $updated" }
                element.put("include", updated)
            }
            for (child in element) {
                updateIncludes(child, oldScope, scope, availableRules)
            }
        } else if (element.isArray) {
            for (child in element) {
                updateIncludes(child, oldScope, scope, inheritedRules)
            }
        }
    }

    private fun resource(name: String): ByteArray =
        checkNotNull(resources.getResourceAsStream("grammars/$name")) { "Missing pinned grammar input: $name" }
            .use { it.readBytes() }
}

internal fun loadTextMateGrammar(payload: ObjectNode): IGrammar =
    Registry().addGrammar(IGrammarSource.fromString(IGrammarSource.ContentType.JSON, payload.toString()))

internal fun sha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
