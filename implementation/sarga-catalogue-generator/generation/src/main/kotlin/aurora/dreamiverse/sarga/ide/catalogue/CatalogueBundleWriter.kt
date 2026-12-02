package aurora.dreamiverse.sarga.ide.catalogue

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

data class CatalogueProvenance(
    val sourceRevision: String,
    val generatorVersion: String,
    val moduleManifestDigest: String,
    val templateInputDigest: String,
)

data class CatalogueBundle(
    val directory: Path,
    val manifest: Path,
    val dialectFiles: Map<CatalogueDialect, Path>,
    val contentDigest: String,
)

class CatalogueBundleWriter {
    private val json = ObjectMapper()
    private val schemaVersion = 1

    fun write(
        catalogues: List<DialectCatalogue>,
        provenance: CatalogueProvenance,
        outputDirectory: Path,
    ): CatalogueBundle {
        val byDialect = catalogues.associateBy(DialectCatalogue::dialect)
        require(catalogues.size == CatalogueDialect.entries.size && byDialect.keys == CatalogueDialect.entries.toSet()) {
            "The bundle must contain exactly one Kotlin catalogue and one Java catalogue."
        }

        val payloads = CatalogueDialect.entries.associateWith { encode(document(byDialect.getValue(it))) }
        val digests = payloads.mapValues { (_, bytes) -> sha256(bytes) }
        val contentDigest = sha256(encode(digests.mapKeys { (dialect, _) -> dialect.id }))
        val manifest = encode(manifest(byDialect, provenance, digests, contentDigest))
        val directory = Files.createDirectories(outputDirectory)
        val files = payloads.mapValues { (dialect, bytes) ->
            publish(directory.resolve(filename(dialect)), bytes)
        }
        // Readers verify the file digests against this manifest.
        val record = publish(directory.resolve("catalogue-manifest.json"), manifest)
        return CatalogueBundle(directory, record, files, contentDigest)
    }

    private fun document(catalogue: DialectCatalogue): Map<String, Any> {
        val modules = catalogue.entries.groupBy { it.declaration.module }.toSortedMap().map { (id, entries) ->
            val ordered = entries.sortedBy { it.declaration.id }
            val exports = ordered.map { entry ->
                val declaration = entry.declaration
                listOf(declaration.id, declaration.returnType, declaration.importPath, declaration.invocation)
            }
            mapOf(
                "id" to id,
                "exportFingerprint" to sha256(encode(exports)),
                "entries" to ordered.map(::completion),
            )
        }
        return mapOf(
            "schemaVersion" to schemaVersion,
            "dialect" to catalogue.dialect.id,
            "completion" to mapOf("modules" to modules),
            "highlighting" to mapOf("grammar" to catalogue.highlighting.payload),
        )
    }

    private fun completion(entry: CompletionEntry): Map<String, Any?> {
        val (declaration, insertion) = entry
        return mapOf(
            "id" to declaration.id,
            "publicExport" to declaration.qualifiedName,
            "label" to declaration.invocation,
            "kind" to declaration.kind.name.lowercase(),
            "invocation" to declaration.invocation,
            "parameters" to declaration.parameters.map {
                mapOf("name" to it.name, "type" to it.type, "hasDefault" to it.hasDefault, "vararg" to it.vararg)
            },
            "returnType" to declaration.returnType,
            "insertion" to insertion.text,
            "imports" to insertion.imports,
            "placeholders" to insertion.placeholders.map { mapOf("index" to it.index, "parameter" to it.parameter) },
            "applicability" to mapOf("receiver" to declaration.receiver, "module" to declaration.module),
            "documentation" to declaration.documentation,
        )
    }

    private fun manifest(
        catalogues: Map<CatalogueDialect, DialectCatalogue>,
        provenance: CatalogueProvenance,
        digests: Map<CatalogueDialect, String>,
        contentDigest: String,
    ): Map<String, Any> = mapOf(
        "schemaVersion" to schemaVersion,
        "generatorVersion" to provenance.generatorVersion,
        "sourceRevision" to provenance.sourceRevision,
        "inputDigests" to mapOf(
            "productModules" to provenance.moduleManifestDigest,
            "completionTemplates" to provenance.templateInputDigest,
        ),
        "contentDigest" to contentDigest,
        "dialects" to CatalogueDialect.entries.associate { dialect ->
            val catalogue = catalogues.getValue(dialect)
            dialect.id to mapOf(
                "file" to filename(dialect),
                "sha256" to digests.getValue(dialect),
                "authoringAvailable" to catalogue.entries.isNotEmpty(),
                "grammarInput" to mapOf(
                    "origin" to catalogue.highlighting.inputOrigin,
                    "sha256" to catalogue.highlighting.inputDigest,
                ),
            )
        },
    )

    private fun filename(dialect: CatalogueDialect): String = "catalogue-${dialect.id}.json"

    private fun publish(file: Path, bytes: ByteArray): Path {
        val scratch = Files.createTempFile(file.parent, ".${file.fileName}.", ".tmp")
        try {
            Files.write(scratch, bytes)
            check(json.readTree(scratch.toFile()).isObject) { "Invalid catalogue JSON at $file." }
            return Files.move(scratch, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(scratch)
        }
    }

    private fun encode(value: Any): ByteArray =
        (canonical(json.valueToTree(value)).toString() + "\n").toByteArray(Charsets.UTF_8)

    private fun canonical(node: JsonNode): JsonNode = when {
        node.isObject -> json.createObjectNode().also { ordered ->
            node.properties().sortedBy { it.key }.forEach { (name, value) ->
                ordered.set<JsonNode>(name, canonical(value))
            }
        }
        node.isArray -> json.createArrayNode().also { ordered ->
            node.forEach { ordered.add(canonical(it)) }
        }
        else -> node
    }
}
