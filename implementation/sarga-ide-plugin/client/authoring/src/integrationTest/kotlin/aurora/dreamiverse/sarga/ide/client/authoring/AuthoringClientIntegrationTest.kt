package aurora.dreamiverse.sarga.ide.client.authoring

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationViewRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.authoring.analysis.AnalysisService
import aurora.dreamiverse.sarga.ide.service.authoring.completion.CompletionService
import aurora.dreamiverse.sarga.ide.service.authoring.documentation.DocumentationService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class AuthoringClientIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `preserves SDK diagnostics and rejects changed or closed unsaved documents`() {
        SargaSdkAdapter().use { sdk ->
            val client = AuthoringClient(AnalysisService(sdk), CompletionService(), DocumentationService(sdk))
            val source = SourceSnapshot(target(root), root.resolve("Workflow.sarga").toUri(), 8, "val workflow = pip")
            val cursor = source.text.length
            val query = SourceQuery(source, "definition", cursor, null, null, null)
            assertEquals("sdk.unsupported", failure(client.update(source)))
            assertEquals("sdk.unsupported", failure(client.complete(source, cursor)))
            assertEquals("sdk.unsupported", failure(client.resolve(source, cursor, "pipeline")))
            assertEquals("sdk.unsupported", failure(client.navigate(query)))
            assertEquals("sdk.unsupported", failure(client.edit(query.copy(action = "rename", text = "preview"))))

            val docs = DocQuery(source.target, "pipeline", null, null)
            assertEquals("sdk.unsupported", failure(client.search(docs)))
            assertEquals("sdk.unsupported", failure(client.documentation(docs)))
            assertEquals("sdk.unsupported", failure(client.example(docs, "preview")))
            val newer = source.copy(version = 9, text = "val workflow = pipeline")
            assertEquals("sdk.unsupported", failure(client.update(newer)))
            assertEquals("analysis.stale", failure(client.resolve(source, cursor, "pipeline")))
            client.close(newer)
            assertEquals("analysis.stale", failure(client.complete(newer, newer.text.length)))
            assertFalse(Files.exists(Path.of(source.uri)))
        }
    }

    @Test
    fun `opens and closes generated documentation through the client`() {
        val project = root.resolve("gallery")
        val sdk = System.getenv("SARGA_SDK_EXECUTABLE")
        run(root, sdk, "init", project.toString())
        run(project, project.resolve("gradlew").toString(), "generateDocsMain", "--console=plain")
        SargaSdkAdapter().use { adapter ->
            val client = AuthoringClient(AnalysisService(adapter), CompletionService(), DocumentationService(adapter))
            val request = DocumentationViewRequest(target(project))
            val operation = client.browse(request)
            try {
                val terminal = assertTimeoutPreemptively<Result<DocumentationView>>(Duration.ofSeconds(75)) {
                    operation.events().use { checkNotNull(it.toList().last().terminal) }
                }
                val view = (terminal as Result.Success).value
                assertEquals(request.target, view.target)
                assertEquals(operation.id, view.id)
                HttpClient.newHttpClient().use { http ->
                    val response = http.send(HttpRequest.newBuilder(view.url).timeout(Duration.ofSeconds(5)).build(),
                        HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, response.statusCode())
                    assertTrue(response.body().contains("Sarga Docs"))
                }
                assertEquals(Result.Success(Unit), client.closeView(view))
            } finally {
                operation.cancel()
            }
        }
    }

    private fun target(project: Path): TargetRef =
        TargetRef(WorkspaceRef("gallery", project.toUri(), 1), ":", "main", System.getenv("SARGA_SDK_EXECUTABLE"),
            "graph", SourceDialect.KOTLIN)

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private fun run(directory: Path, vararg arguments: String) {
        val sdk = Path.of(System.getenv("SARGA_SDK_EXECUTABLE")).toRealPath().parent.parent
        val log = Files.createTempFile(root, "docs-", ".log")
        val builder = ProcessBuilder(*arguments).directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile())
        builder.environment()["SARGA_HOME"] = sdk.toString()
        val process = builder.start()
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), Files.readString(log))
        } finally {
            if (process.isAlive) {
                process.descendants().use { it.forEach(ProcessHandle::destroyForcibly) }
                process.destroyForcibly()
            }
        }
    }
}
