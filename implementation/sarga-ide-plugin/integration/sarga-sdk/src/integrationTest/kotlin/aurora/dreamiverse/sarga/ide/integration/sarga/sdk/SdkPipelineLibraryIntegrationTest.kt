package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
class SdkPipelineLibraryIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun discoversExactLibraryRevisionsAlongsideARunnableProjectPipeline() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val preview =
            Files.copy(
                reference.resolve("examples/blender/acting/pipelines/preview.yaml"),
                project.root.resolve("preview.yaml"),
            )
        val revisions = listOf("1", "1.1.0")
        val fixture = PreviewPipelineLibrary(project)
        fixture.install(preview, revisions)
        val localId = ":acting-preview"
        Files.writeString(
            project.root.resolve("sarga.run.json"),
            """{"pipelines":[{"id":"$localId","source":"preview.yaml"}]}""",
        )

        SargaSdkAdapter().use { adapter ->
            val providers = (adapter.bind(target) as Result.Success).value
            val query = PipelineQuery(target, null, null, grant(target, "pipeline.discover"))
            val page = (providers.pipelines.discover(query) as Result.Success).value
            val entries = page.items.associateBy { it.id }
            assertEquals(revisions.map(fixture::selector).toSet() + localId, entries.keys)
            val local = entries.getValue(localId)
            assertEquals("1", local.version)
            assertTrue(local.runnable)
            assertEquals(preview.toRealPath().toUri(), local.ref?.uri)

            for (revision in revisions) {
                val entry = entries.getValue(fixture.selector(revision))
                assertEquals(revision, entry.version)
                assertEquals("example.acting:preview-pipelines:1.0.0", entry.origin)
                assertFalse(entry.runnable)
                assertNull(entry.ref)
            }

            val selector = fixture.selector(revisions.last())
            val searched = providers.pipelines.discover(query.copy(term = selector))
            assertEquals(entries.getValue(selector), (searched as Result.Success).value.items.single())
            val launch =
                PipelineRequest(
                    target,
                    checkNotNull(local.ref),
                    null,
                    emptyList(),
                    null,
                    grant(target, "pipeline.run"),
                    entries.getValue(selector),
                )
            val events =
                providers.pipelines
                    .run(launch)
                    .events()
                    .use { it.toList() }
            val rejected = (events.last().terminal as Result.Failure).diagnostics.single()
            assertEquals("pipeline.registration", rejected.code)
            assertTrue(events.none { it.stage == "process-started" })
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")
}

/** Packages the reference acting preview as an actual resource library for the native catalogue command. */
private class PreviewPipelineLibrary(
    private val project: InstalledSdkProject,
) {
    private val json = ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
    private val coordinate = mapOf("group" to "example.acting", "module" to "preview-pipelines", "version" to "1.0.0")
    private val owner = mapOf("projectPath" to ":", "localId" to "pipelines")
    private val definition = "example.acting.preview"
    private val definitionPath = "resources/main/pipelines/preview.yaml"

    fun selector(revision: String): String = "library:example.acting:preview-pipelines:1.0.0:$definition@$revision"

    fun install(
        preview: Path,
        revisions: List<String>,
    ) {
        val resources =
            sortedMapOf(
                "resources/main/META-INF/sarga/pipelines/catalogue.json" to
                    json.writeValueAsBytes(
                        catalogue(revisions),
                    ),
                definitionPath to Files.readAllBytes(preview),
            )
        val archive = project.root.resolve("preview-pipelines.jar")
        ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
            val manifest = json.writeValueAsBytes(manifest(resources))
            for ((path, bytes) in resources + ("META-INF/sarga/library.json" to manifest)) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val declaration =
            mapOf(
                "schemaVersion" to 1,
                "projects" to listOf(mapOf("projectPath" to ":", "directory" to "")),
                "targets" to emptyList<Any>(),
                "libraries" to
                    listOf(
                        mapOf(
                            "coordinate" to coordinate,
                            "path" to archive.fileName.toString(),
                            "sha256" to digest(Files.readAllBytes(archive)),
                        ),
                    ),
            )
        json.writeValue(project.root.resolve("sarga.project.json").toFile(), declaration)
    }

    private fun catalogue(revisions: List<String>): Map<String, Any> {
        val entries =
            revisions.map { revision ->
                mapOf(
                    "identity" to mapOf("id" to definition, "version" to revision),
                    "format" to mapOf("id" to "sarga.pipeline.yaml", "version" to 1),
                    "definition" to definitionPath,
                    "bases" to sequence("pipeline-catalogue-dependency"),
                    "compositions" to sequence("pipeline-catalogue-dependency"),
                )
            }
        return mapOf(
            "schemaVersion" to 1,
            "kind" to "sarga-pipeline-catalogue",
            "owner" to mapOf("coordinate" to coordinate, "target" to owner),
            "entries" to sequence("pipeline-catalogue-entry", entries),
        )
    }

    private fun manifest(resources: Map<String, ByteArray>): Map<String, Any> {
        val identity = json.readTree(project.root.resolve("sarga.build.json").toFile())
        val language = identity.path("compilerVersion").textValue().substringBeforeLast('.')
        val versions = capabilityVersions()
        val inventory =
            resources.map { (path, bytes) ->
                mapOf("path" to path, "sizeBytes" to bytes.size.toString(), "sha256" to digest(bytes))
            }
        return mapOf(
            "schemaVersion" to COMPONENT_LIBRARY_SCHEMA_VERSION,
            "kind" to "sarga-component-library",
            "coordinate" to coordinate,
            "target" to owner,
            "requires" to
                mapOf(
                    "sargaVersion" to identity.path("sargaVersion").textValue(),
                    "capabilities" to sequence("library-capability", versions),
                ),
            "jvm" to
                mapOf(
                    "target" to identity.path("jvmTarget").intValue(),
                    "languageVersion" to language,
                    "apiVersion" to language,
                ),
            "resources" to sequence("library-resource", inventory),
            "extensions" to sequence("library-extension"),
            "schemas" to sequence("library-schema-export"),
            "dependencies" to sequence("library-dependency"),
        )
    }

    private fun capabilityVersions(): List<Map<String, String>> {
        val arguments = listOf("modules", "list", "--sort", "id", "--format", "json", "--page-size", "100")
        val output = project.sdkCommand(arguments)
        val installed =
            json.readTree(output).path("rows").associate {
                it.path("id").asText() to
                    it.path("version").asText()
            }
        return baseline.map { id -> mapOf("id" to id, "exactVersion" to installed.getValue(id)) }
    }

    private fun sequence(
        suffix: String,
        records: List<Map<String, Any>> = emptyList(),
    ): Map<String, Any> {
        val header =
            mapOf(
                "canonicalLayout" to mapOf("id" to "sarga.build.declaration-json", "version" to 1),
                "count" to records.size.toString(),
                "elementContract" to mapOf("id" to "sarga.build.$suffix", "version" to 1),
                "semanticMetadata" to emptyMap<String, Any>(),
            )
        val canonical = records.map(json::writeValueAsBytes)
        val logical = MessageDigest.getInstance("SHA-256")
        logical.update("sarga.logical-sequence/v1\u0000".toByteArray(Charsets.US_ASCII))
        for (frame in listOf(json.writeValueAsBytes(header)) + canonical) {
            logical.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(frame.size.toLong()).array())
            logical.update(frame)
        }
        return header +
            mapOf(
                "kind" to "inline",
                "contentId" to HexFormat.of().formatHex(logical.digest()),
                "items" to canonical.map(HexFormat.of()::formatHex),
            )
    }

    private fun digest(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        const val COMPONENT_LIBRARY_SCHEMA_VERSION = 3
        val baseline =
            listOf(
                "core",
                "creative-core",
                "language",
                "sarga.blender",
                "sarga.build",
                "sarga.components",
                "sarga.execution",
            )
    }
}
