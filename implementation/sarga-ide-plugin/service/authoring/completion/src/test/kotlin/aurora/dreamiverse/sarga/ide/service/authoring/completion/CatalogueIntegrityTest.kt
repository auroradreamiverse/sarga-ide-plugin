package aurora.dreamiverse.sarga.ide.service.authoring.completion

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class CatalogueIntegrityTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun readsTheCheckedPipelineArtifactAndRejectsAnOldSelection() {
        withReader(pipelineCatalogue) { reader ->
            val ref = value(reader.bundled(SourceDialect.KOTLIN))
            val entries = value(reader.read(ref))
            val pipeline = entries.values.single()
            assertEquals(":orchestration.pipeline", pipeline.moduleId)
            assertEquals("pipeline(id, version) { block }", pipeline.insertion.insertion)
            assertEquals(
                listOf("id", "version", "block"),
                pipeline.insertion.placeholders.map {
                    pipeline.insertion.insertion.substring(it.start, it.end)
                },
            )
            assertEquals("catalogue.stale", failure(reader.read(ref.copy(sourceRevision = "0".repeat(40)))))
            withReader("[]") { corruptedReader ->
                assertEquals("catalogue.invalid", failure(corruptedReader.read(ref)))
            }
        }
    }

    @Test
    fun rejectsOutdatedManifestFormatsAndIncorrectArtifactNames() {
        val changes =
            mapOf(
                "Unsupported catalogue manifest schema" to { manifest: ObjectNode -> manifest.put("schemaVersion", 1) },
                "Invalid Sarga catalogue revision" to
                    { manifest: ObjectNode -> manifest.put("sourceRevision", "working-copy") },
                "Incorrect catalogue filename" to { manifest: ObjectNode ->
                    (manifest.at("/dialects/kotlin") as ObjectNode).put("file", "catalogue-java.json")
                },
                "authoring availability differs" to { manifest: ObjectNode ->
                    (manifest.at("/dialects/kotlin") as ObjectNode).put("authoringAvailable", false)
                },
                "authoring availability differs from its data" to { manifest: ObjectNode ->
                    (manifest.at("/dialects/kotlin") as ObjectNode).put("authoringAvailable", "true")
                },
                "Expected a text value" to { manifest: ObjectNode -> manifest.put("sourceRevision", 1) },
            )
        for ((reason, change) in changes) {
            reject(pipelineCatalogue, reason) { manifest -> change(manifest) }
        }
    }

    @Test
    fun rejectsAStreamThatCannotSupplyOneCompletionTableForTheProjectDialect() {
        val invalidStreams =
            listOf(
                "[]",
                "{}",
                """{"schemaVersion": 2, "dialect": "kotlin", "completion": []}""",
                pipelineCatalogue.replace("\"schemaVersion\": 2", "\"schemaVersion\": 1"),
                pipelineCatalogue.replace("\"schemaVersion\": 2", "\"schemaVersion\": \"2\""),
                pipelineCatalogue.replace("\"schemaVersion\": 2", "\"schemaVersion\": 2, \"schemaVersion\": 2"),
                pipelineCatalogue.replace("\"dialect\": \"kotlin\"", "\"dialect\": \"java\""),
                pipelineCatalogue.replace("\"dialect\": \"kotlin\"", "\"dialect\": 3"),
                pipelineCatalogue.replace(
                    "\"dialect\": \"kotlin\"",
                    "\"dialect\": \"kotlin\", \"dialect\": \"kotlin\"",
                ),
                pipelineCatalogue.replace("\"completion\": {", "\"completion\": null, \"completion\": {"),
                pipelineCatalogue.replace("\"completion\": {", "\"wrongTable\": {"),
                "$pipelineCatalogue {}",
            )
        for (invalid in invalidStreams) {
            withReader(invalid) { reader ->
                assertEquals("catalogue.invalid", failure(reader.bundled(SourceDialect.KOTLIN)))
            }
        }
    }

    @Test
    fun rejectsRowsWithCorruptColumnsParametersOrPlaceholders() {
        val replacements =
            listOf(
                Triple("\"owner\", \"name\"", "\"name\", \"name\"", "Unsupported catalogue completion columns"),
                Triple("\"owner\", \"name\"", "\"name\"", "Unsupported catalogue completion columns"),
                Triple("\"owner\", \"name\"", "3, \"name\"", "Invalid completion column"),
                Triple("\"imports\": [[6]]", "\"imports\": 6", "Expected catalogue array"),
                Triple("0, \"pipeline\", \"function\"", "0, null, \"function\"", "Missing completion name"),
                Triple("0, \"pipeline\", \"function\"", "0, \"pipeline\", \"keyword\"", "Invalid completion kind"),
                Triple("\"function\", null, 0", "\"function\", 5, 0", "Invalid completion label"),
                Triple("\"id\", 1, 0", "\"id\", 99, 0", "Catalogue table index is out of range"),
                Triple("\"id\", 1, 0", "\"id\", null, 0", "Missing parameter type"),
                Triple("\"id\", 1, 0", "null, 1, 0", "Missing parameter name"),
                Triple("\"id\", 1, 0", "\"id\", 1, \"0\"", "Invalid parameter"),
                Triple("\"id\", 1, 0", "\"id\", 1, 4", "Invalid parameter"),
                Triple("\"id\", 1, 0", "\"id\", 1", "Invalid parameter"),
                Triple("[\"id\", 1, 0]", "3", "Invalid parameter"),
                Triple("\"imports\": [[6]]", "\"imports\": [[null]]", "Missing import"),
                Triple("[1, \"id\"]", "[0, \"id\"]", "Unexpected placeholder"),
                Triple("[1, \"id\"]", "[1, \"spec\"]", "Unexpected placeholder"),
                Triple("[1, \"id\"]", "[\"1\", \"id\"]", "Unexpected placeholder"),
                Triple("[1, \"id\"]", "[1]", "Unexpected placeholder"),
                Triple("[3, \"block\"]", "null", "Unexpected placeholder"),
                Triple("[3, \"block\"]", "[3, \"block\"], [4, \"tail\"]", "Missing completion snippet placeholder"),
                Triple("\"entries\": [[0,", "\"entries\": [[ \"0\",", "Catalogue table index is out of range"),
                Triple("\"entries\": [[0,", "\"entries\": [[ -1,", "Catalogue table index is out of range"),
                Triple("null, null]]}", "null]]}", "Invalid completion row"),
                Triple(":orchestration.pipeline", "", "Invalid or duplicate catalogue module"),
                Triple("2".repeat(64), "incomplete", "Invalid or duplicate catalogue module"),
                Triple("\"String\", \"Int\"", "8, \"Int\"", "Missing parameter type"),
            )
        for ((original, replacement, reason) in replacements) {
            val corrupted = pipelineCatalogue.replace(original, replacement)
            check(corrupted != pipelineCatalogue)
            reject(corrupted, reason)
        }
    }

    @Test
    fun rejectsDuplicateIdentityAndPreservesTypedVarargsAndEscapedPlaceholderText() {
        val pipelineRow = """[0, "pipeline", "function", null, 0, 4, 5, 0, 0, null, null]"""
        val repeatedEntry = pipelineCatalogue.replace("[$pipelineRow]", "[$pipelineRow, $pipelineRow]")
        reject(repeatedEntry, "Duplicate completion export kotlin::orchestration.pipeline:function:")
        val duplicateModule = json.readTree(pipelineCatalogue) as ObjectNode
        val modules = (duplicateModule.get("completion") as ObjectNode).withArray("modules")
        modules.add(modules[0])
        reject(json.writeValueAsString(duplicateModule), "Invalid or duplicate catalogue module")

        val recipe = pipelineCatalogue.replace("\"id\", 1, 0", "\"id\", 1, 2")
        val escaped =
            recipe.replace("$marker{1:id}", "$marker{1:\\\\${marker}id}").replace(
                "[1, \"id\"]",
                "[1, \"${marker}id\"]",
            )
        withReader(escaped) { reader ->
            val ref = value(reader.bundled(SourceDialect.KOTLIN))
            val entry = value(reader.read(ref)).values.single()
            assertTrue(entry.id.contains("vararg:String"))
            assertEquals("pipeline(${marker}id, version) { block }", entry.insertion.insertion)
        }
    }

    private fun reject(
        body: String,
        reason: String,
        updateManifest: (ObjectNode) -> Unit = {},
    ) {
        withReader(body, updateManifest) { reader ->
            val problem =
                assertInstanceOf(
                    Result.Failure::class.java,
                    reader.bundled(SourceDialect.KOTLIN),
                ).diagnostics.single()
            assertEquals("catalogue.invalid", problem.code)
            assertTrue(problem.message.contains(reason), problem.message)
        }
    }

    private fun withReader(
        body: String,
        updateManifest: (ObjectNode) -> Unit = {},
        operation: (CatalogueReader) -> Unit,
    ) {
        val location = Files.createTempDirectory(root, "completion")
        val directory = Files.createDirectory(location.resolve("catalogue"))
        val bytes = body.encodeToByteArray()
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val manifest = json.readTree(manifest(digest)) as ObjectNode
        updateManifest(manifest)
        Files.writeString(directory.resolve("catalogue-manifest.json"), json.writeValueAsString(manifest))
        Files.write(directory.resolve("catalogue-kotlin.json"), bytes)
        URLClassLoader(arrayOf(location.toUri().toURL()), null).use { operation(CatalogueReader(it)) }
    }

    private fun manifest(digest: String): String =
        """
        {
          "schemaVersion": 2,
          "sourceRevision": "${"1".repeat(40)}",
          "dialects": {"kotlin": {"file": "catalogue-kotlin.json", "sha256": "$digest", "authoringAvailable": true}}
        }
        """.trimIndent()

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private val json = ObjectMapper()
    private val marker = '$'
    private val pipelineCatalogue =
        """
        {
          "schemaVersion": 2,
          "dialect": "kotlin",
          "completion": {
            "columns": ["owner", "name", "kind", "label", "parameters", "returnType", "insertion",
                        "imports", "placeholders", "receiver", "documentation"],
            "strings": [
              "aurora.dreamiverse.sarga.orchestration.pipeline.source.authoring", "String", "Int",
              "PipelineDocumentBuilder.() -> Unit", "PipelineDocument",
              "pipeline($marker{1:id}, $marker{2:version}) { $marker{3:block} }",
              "aurora.dreamiverse.sarga.orchestration.pipeline.source.authoring.pipeline"
            ],
            "parameters": [[["id", 1, 0], ["version", 2, 0], ["block", 3, 0]]],
            "imports": [[6]],
            "placeholders": [[[1, "id"], [2, "version"], [3, "block"]]],
            "modules": [
              {"id": ":orchestration.pipeline", "exportFingerprint": "${"2".repeat(64)}",
               "entries": [[0, "pipeline", "function", null, 0, 4, 5, 0, 0, null, null]]}
            ]
          }
        }
        """.trimIndent()
}
