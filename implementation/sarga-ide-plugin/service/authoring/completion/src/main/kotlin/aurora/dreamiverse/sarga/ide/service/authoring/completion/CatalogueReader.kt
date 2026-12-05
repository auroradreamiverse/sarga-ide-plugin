package aurora.dreamiverse.sarga.ide.service.authoring.completion

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CatalogueRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

internal class CatalogueReader(private val resources: ClassLoader = CatalogueReader::class.java.classLoader) {
    private val cache = ConcurrentHashMap<SourceDialect, Result<LoadedCatalogue>>()
    private val json = ObjectMapper()

    fun bundled(dialect: SourceDialect): Result<CatalogueRef> = when (val result = bundle(dialect)) {
        is Result.Success -> Result.success(result.value.ref)
        is Result.Failure -> result
    }

    fun read(ref: CatalogueRef): Result<Map<String, TemplateEntry>> = when (val result = bundle(ref.dialect)) {
        is Result.Failure -> result
        is Result.Success -> if (result.value.ref == ref) Result.success(result.value.entries)
        else Result.Failure(listOf(catalogueDiagnostic("catalogue.stale", "The catalogue changed after selection.")))
    }

    private fun bundle(dialect: SourceDialect): Result<LoadedCatalogue> = cache.computeIfAbsent(dialect) { selected ->
        try {
            val manifest = resource("catalogue-manifest.json").openStream().use { json.readTree(it) }
            require(manifest.path("schemaVersion").intValue() == SCHEMA) { "Unsupported catalogue manifest schema." }
            val revision = manifest.text("sourceRevision")
            require(revision.matches(gitId)) { "Invalid Sarga catalogue revision." }
            val dialectInfo = manifest.required("dialects").required(selected.id)
            val name = "catalogue-${selected.id}.json"
            require(dialectInfo.text("file") == name) { "Incorrect catalogue filename for ${selected.id}." }
            val file = resource(name)
            val bytes = file.openStream().use { it.readBytes() }
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            require(digest == dialectInfo.text("sha256")) { "Catalogue file checksum differs from the manifest." }

            val table = CatalogueTable(completion(bytes, selected), selected)
            val fingerprints = table.fingerprints()
            val entries = table.entries()
            val availability = dialectInfo.required("authoringAvailable")
            require(availability.isBoolean && entries.isNotEmpty() == availability.booleanValue()) {
                "Catalogue manifest authoring availability differs from its data."
            }
            val ref = CatalogueRef(file.toURI(), SCHEMA.toString(), digest, revision, selected, fingerprints)
            Result.success(LoadedCatalogue(ref, entries))
        } catch (failure: Exception) {
            val reason = failure.message ?: failure.javaClass.simpleName
            Result.Failure(listOf(catalogueDiagnostic("catalogue.invalid", "Could not load ${selected.id} completions. $reason")))
        }
    }

    private fun resource(name: String): java.net.URL =
        resources.getResource("catalogue/$name") ?: error("Missing catalogue resource $name.")

    private fun completion(bytes: ByteArray, expected: SourceDialect): JsonNode = json.factory.createParser(bytes).use { parser ->
        require(parser.nextToken() == JsonToken.START_OBJECT) { "Expected a catalogue object." }
        var schema: Int? = null
        var dialect: String? = null
        var payload: JsonNode? = null
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "schemaVersion" -> {
                    require(schema == null && parser.currentToken() == JsonToken.VALUE_NUMBER_INT)
                    schema = parser.intValue
                }
                "dialect" -> {
                    require(dialect == null && parser.currentToken() == JsonToken.VALUE_STRING)
                    dialect = parser.text
                }
                "completion" -> {
                    require(payload == null)
                    payload = json.readTree(parser)
                }
                else -> parser.skipChildren()
            }
        }
        require(parser.currentToken() == JsonToken.END_OBJECT && parser.nextToken() == null &&
            schema == SCHEMA && dialect == expected.id && payload?.isObject == true) {
            "The catalogue schema or dialect does not match the project."
        }
        checkNotNull(payload)
    }

    private data class LoadedCatalogue(val ref: CatalogueRef, val entries: Map<String, TemplateEntry>)

    companion object {
        private const val SCHEMA = 2
        private val gitId = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
    }
}

internal fun catalogueDiagnostic(code: String, message: String): Diagnostic =
    Diagnostic(code, "warning", message, null, null, null)

internal fun JsonNode.text(name: String): String =
    required(name).textValue() ?: error("Expected a text value for catalogue field '$name'.")
