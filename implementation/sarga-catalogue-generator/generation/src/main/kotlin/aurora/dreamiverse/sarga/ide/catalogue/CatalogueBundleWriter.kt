package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.util.DefaultIndenter
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

data class CatalogueProvenance(
    val sourceRevision: String,
    val generatorVersion: String,
    val moduleManifestDigest: String,
    val templateInputDigest: String,
    /** SHA-256 of the public authoring manifest produced by the selected Sarga build. */
    val publicAuthoringDigest: String? = null,
)

data class CatalogueBundle(
    val directory: Path,
    val manifest: Path,
    val dialectFiles: Map<CatalogueDialect, Path>,
    val contentDigest: String,
)

class CatalogueBundleWriter {
    private val json = ObjectMapper()
    private val schemaVersion = 2

    fun write(
        catalogues: List<DialectCatalogue>,
        provenance: CatalogueProvenance,
        outputDirectory: Path,
        fingerprints: Map<CatalogueDialect, Map<String, String>> = emptyMap(),
    ): CatalogueBundle {
        val byDialect = catalogues.associateBy(DialectCatalogue::dialect)
        require(
            catalogues.size == CatalogueDialect.entries.size && byDialect.keys == CatalogueDialect.entries.toSet(),
        ) {
            "The bundle must contain exactly one Kotlin catalogue and one Java catalogue."
        }

        val documents =
            CatalogueDialect.entries.associateWith { dialect ->
                document(byDialect.getValue(dialect), fingerprints[dialect].orEmpty())
            }
        val payloads = documents.mapValues { (_, document) -> prettify(document) }
        val digests = payloads.mapValues { (_, bytes) -> sha256(bytes) }
        val semanticDigests = documents.mapValues { (_, document) -> sha256(encode(document)) }
        val contentDigest = sha256(encode(semanticDigests.mapKeys { (dialect, _) -> dialect.id }))
        val manifest = prettify(manifest(byDialect, provenance, digests, contentDigest))
        val directory = Files.createDirectories(outputDirectory)
        val files =
            payloads.mapValues { (dialect, bytes) ->
                publish(directory.resolve(filename(dialect)), bytes)
            }
        // Readers verify the file digests against this manifest.
        val record = publish(directory.resolve("catalogue-manifest.json"), manifest)
        return CatalogueBundle(directory, record, files, contentDigest)
    }

    private fun document(
        catalogue: DialectCatalogue,
        fingerprints: Map<String, String>,
    ): Map<String, Any> {
        val completions = CompletionTable()
        val entries = catalogue.entries.groupBy { it.declaration.module }
        val modules =
            (entries.keys + fingerprints.keys).sorted().map { id ->
                val ordered = entries[id].orEmpty().sortedBy { it.declaration.id }
                mapOf(
                    "id" to id,
                    "exportFingerprint" to (fingerprints[id] ?: legacyFingerprint(ordered)),
                    "entries" to ordered.map(completions::entry),
                )
            }
        return mapOf(
            "schemaVersion" to schemaVersion,
            "dialect" to catalogue.dialect.id,
            "completion" to completions.document(modules),
            "highlighting" to mapOf("grammar" to catalogue.highlighting.payload),
        )
    }

    private fun legacyFingerprint(entries: List<CompletionEntry>): String =
        sha256(
            encode(
                entries.map { entry ->
                    val declaration = entry.declaration
                    listOf(declaration.id, declaration.returnType, declaration.importPath, declaration.invocation)
                },
            ),
        )

    private fun manifest(
        catalogues: Map<CatalogueDialect, DialectCatalogue>,
        provenance: CatalogueProvenance,
        digests: Map<CatalogueDialect, String>,
        contentDigest: String,
    ): Map<String, Any> =
        mapOf(
            "schemaVersion" to schemaVersion,
            "generatorVersion" to provenance.generatorVersion,
            "sourceRevision" to provenance.sourceRevision,
            "inputDigests" to (
                mapOf(
                    "productModules" to provenance.moduleManifestDigest,
                    "completionTemplates" to provenance.templateInputDigest,
                ) + listOfNotNull(provenance.publicAuthoringDigest?.let { "publicAuthoring" to it })
            ),
            "contentDigest" to contentDigest,
            "dialects" to
                CatalogueDialect.entries.associate { dialect ->
                    val catalogue = catalogues.getValue(dialect)
                    dialect.id to
                        mapOf(
                            "file" to filename(dialect),
                            "sha256" to digests.getValue(dialect),
                            "authoringAvailable" to catalogue.entries.isNotEmpty(),
                            "grammarInput" to
                                mapOf(
                                    "origin" to catalogue.highlighting.inputOrigin,
                                    "sha256" to catalogue.highlighting.inputDigest,
                                ),
                        )
                },
        )

    private fun filename(dialect: CatalogueDialect): String = "catalogue-${dialect.id}.json"

    private fun publish(
        file: Path,
        bytes: ByteArray,
    ): Path {
        val scratch = Files.createTempFile(file.parent, ".${file.fileName}.", ".tmp")
        try {
            Files.write(scratch, bytes)
            return Files.move(scratch, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(scratch)
        }
    }

    private fun prettify(value: Map<String, Any>): ByteArray {
        val indent = DefaultIndenter("  ", "\n")
        val printer = DefaultPrettyPrinter().withObjectIndenter(indent).withArrayIndenter(indent)
        val output = ByteArrayOutputStream()
        json.factory.createGenerator(output).use { writer ->
            writer.prettyPrinter = printer
            writeIndented(writer, canonical(json.valueToTree(value)))
            writer.writeRaw('\n')
        }
        return output.toByteArray()
    }

    private fun writeIndented(
        writer: JsonGenerator,
        node: JsonNode,
        row: Boolean = false,
    ) {
        when {
            node.isObject -> {
                writer.writeStartObject()
                for ((name, value) in node.properties()) {
                    writer.writeFieldName(name)
                    writeIndented(writer, value)
                }
                writer.writeEndObject()
            }

            node.isArray && row -> {
                writer.writeRawValue(node.toString())
            }

            node.isArray -> {
                writer.writeStartArray()
                node.forEach { writeIndented(writer, it, row = true) }
                writer.writeEndArray()
            }

            else -> {
                json.writeTree(writer, node)
            }
        }
    }

    private fun encode(value: Any): ByteArray =
        (canonical(json.valueToTree(value)).toString() + "\n").toByteArray(Charsets.UTF_8)

    private fun canonical(node: JsonNode): JsonNode =
        when {
            node.isObject -> {
                json.createObjectNode().also { ordered ->
                    node.properties().sortedBy { it.key }.forEach { (name, value) ->
                        ordered.set<JsonNode>(name, canonical(value))
                    }
                }
            }

            node.isArray -> {
                json.createArrayNode().also { ordered ->
                    node.forEach { ordered.add(canonical(it)) }
                }
            }

            else -> {
                node
            }
        }
}
