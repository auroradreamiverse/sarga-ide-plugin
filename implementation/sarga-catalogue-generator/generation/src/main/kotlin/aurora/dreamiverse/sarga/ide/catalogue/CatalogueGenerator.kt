package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path

class CatalogueGenerator {
    private val json = ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    private val generatorVersion = "1.0.0"

    fun generate(
        checkoutPath: Path,
        sourceRevision: String,
        outputDirectory: Path,
        templatesPath: Path? = null,
        fingerprintsPath: Path? = null,
    ): CatalogueBundle {
        val checkout = SargaCheckout.open(checkoutPath, sourceRevision)
        val destination = outputDirectory.toAbsolutePath().normalize()
        val parent = generateSequence(destination, Path::getParent).first(Files::exists)
        val resolvedOutput = parent.toRealPath().resolve(parent.relativize(destination))
        require(!resolvedOutput.startsWith(checkout.root)) { "Catalogue output must be outside the Sarga checkout." }
        val fingerprints = PublicAuthoringFingerprints.read(checkout, fingerprintsPath)

        val templates = templatesPath?.let(Files::readAllBytes) ?: "{}".toByteArray(Charsets.UTF_8)
        val overrides = readTemplates(templates)
        val declarations = PublicSyntaxReader().read(checkout)
        val entries = TemplateInputs().entries(declarations, overrides).groupBy { it.declaration.dialect }
        val highlighting = HighlightingGrammarGenerator()
        val validator = CatalogueValidator()
        val catalogues =
            CatalogueDialect.entries.map { dialect ->
                DialectCatalogue(dialect, entries[dialect].orEmpty(), highlighting.generate(dialect)).also {
                    validator.validate(it, declarations)
                }
            }
        val manifest = checkout.readSource(Path.of("gradle", "product-modules.json"))
        val provenance =
            CatalogueProvenance(
                checkout.revision,
                generatorVersion,
                sha256(manifest.toByteArray(Charsets.UTF_8)),
                sha256(templates),
                fingerprints.digest,
            )
        val published = CatalogueDialect.entries.associateWith(fingerprints::forDialect)
        return CatalogueBundleWriter().write(catalogues, provenance, resolvedOutput, published)
    }

    private fun readTemplates(bytes: ByteArray): Map<String, CompletionInsertion> {
        val templates = json.readTree(bytes)
        require(templates.isObject) { "Catalogue templates must be an object keyed by public declaration ID." }
        return templates.properties().associate { (id, template) ->
            val text = template.required("text")
            val imports = template.required("imports")
            val placeholders = template.required("placeholders")
            require(text.isTextual && imports.isArray && imports.all(JsonNode::isTextual) && placeholders.isArray) {
                "Invalid completion template for $id."
            }
            id to
                CompletionInsertion(
                    text.asText(),
                    imports.map(JsonNode::asText),
                    placeholders.map { placeholder ->
                        val index = placeholder.required("index")
                        val parameter = placeholder.required("parameter")
                        require(index.isIntegralNumber && index.canConvertToInt() && parameter.isTextual) {
                            "Invalid completion placeholder for $id."
                        }
                        TemplatePlaceholder(index.intValue(), parameter.asText())
                    },
                )
        }
    }

    companion object {
        private const val REQUIRED_ARGUMENTS = 3
        private const val FINGERPRINT_OPTION = "--fingerprints="

        @JvmStatic
        fun main(args: Array<String>) {
            val inputs = args.drop(REQUIRED_ARGUMENTS)
            val published = inputs.lastOrNull()?.takeIf { it.startsWith(FINGERPRINT_OPTION) }
            val positional = if (published != null) args.dropLast(1) else args.toList()
            require(positional.size in REQUIRED_ARGUMENTS..(REQUIRED_ARGUMENTS + 1)) {
                "Expected checkout directory, source revision, output directory and optional templates."
            }
            val bundle =
                CatalogueGenerator().generate(
                    Path.of(args[0]),
                    args[1],
                    Path.of(args[2]),
                    positional.getOrNull(REQUIRED_ARGUMENTS)?.let(Path::of),
                    published?.removePrefix(FINGERPRINT_OPTION)?.let(Path::of),
                )
            println("Sarga catalogue bundle: ${bundle.manifest} (${bundle.contentDigest})")
        }
    }
}
