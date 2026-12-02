package aurora.dreamiverse.sarga.ide.service.authoring.documentation

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationViewRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class DocumentationServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `serves a real Sarga documentation plan and closes its site when the view ends`() {
        val project = root.resolve("gallery")
        val cli = System.getenv("SARGA_SDK_EXECUTABLE")
        run(root, listOf(cli, "init", project.toString()))
        run(project, listOf(project.resolve("gradlew").toString(), "generateDocsMain", "--console=plain"))
        assertTrue(Files.isRegularFile(project.resolve("docs/main.dplan")))
        val target = target(project)
        SargaSdkAdapter().use { sdk ->
            val service = DocumentationService(sdk)
            val operation = service.browse(DocumentationViewRequest(target))
            val view = assertTimeoutPreemptively<DocumentationView>(Duration.ofSeconds(75)) {
                success(terminal(operation))
            }
            assertEquals(operation.id, view.id)
            assertEquals(target, view.target)
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().use { client ->
                val response = response(client, view.url)
                assertEquals(200, response.statusCode())
                assertTrue(response.body().contains("Sarga Docs"))
                assertEquals(Result.Success(Unit), service.closeView(view))
                assertTimeoutPreemptively(Duration.ofSeconds(8)) {
                    while (reachable(client, view.url)) Thread.sleep(30)
                }
                assertEquals(Result.Success(Unit), service.closeView(view))
            }
        }
    }

    @Test
    fun `reports structured lookup as unavailable and rejects browsing outside the selected project`() {
        val project = Files.createDirectory(root.resolve("gallery"))
        val target = target(project)
        SargaSdkAdapter().use { sdk ->
            val service = DocumentationService(sdk)
            val search = DocQuery(target, null, "pipeline", null)
            assertEquals("sdk.unsupported", failure(service.search(search)))
            assertEquals("documentation.invalid", failure(service.open(search)))
            assertEquals("documentation.invalid", failure(service.example(search, "")))
            val outside = service.browse(DocumentationViewRequest(target, root.toUri()))
            val failed = assertInstanceOf(Result.Failure::class.java, terminal(outside))
            assertTrue(failed.diagnostics.single().message.contains("existing module directory"))
        }
    }

    private fun run(directory: Path, args: List<String>) {
        val sdk = Path.of(System.getenv("SARGA_SDK_EXECUTABLE")).toRealPath().parent.parent
        val log = Files.createTempFile(root, "docs-", ".log")
        val builder = ProcessBuilder(args).directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile())
        builder.environment()["SARGA_HOME"] = sdk.toString()
        val process = builder.start()
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.descendants().use { it.forEach(ProcessHandle::destroyForcibly) }
            process.destroyForcibly()
            error("Sarga documentation preparation timed out: ${Files.readString(log)}")
        }
        check(process.exitValue() == 0) { Files.readString(log) }
    }

    private fun target(project: Path): TargetRef =
        TargetRef(WorkspaceRef("gallery", project.toUri(), 1), ":", "main",
            System.getenv("SARGA_SDK_EXECUTABLE"), "graph", SourceDialect.KOTLIN)

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun response(client: HttpClient, uri: URI): HttpResponse<String> =
        client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString())

    private fun reachable(client: HttpClient, uri: URI): Boolean = try {
        response(client, uri)
        true
    } catch (_: IOException) {
        false
    }
}
