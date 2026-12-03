package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationViewRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.HttpURLConnection.HTTP_OK
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkDocumentationIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun servesTheGeneratedDocumentationUntilItsViewIsClosed() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        project.generateDocumentation()
        assertTrue(Files.isRegularFile(project.root.resolve("docs/main.dplan")))

        SargaSdkAdapter().use { adapter ->
            val operation = adapter.browseDocs(DocumentationViewRequest(target))
            val view = value(terminal(operation))
            assertEquals(operation.id, view.id)
            assertEquals(target, view.target)
            assertTrue(view.sdkRevision.isNotBlank())
            assertEquals("http", view.url.scheme)
            val language = value(adapter.bind(target)).language
            val second =
                value(terminal(language.browseDocs(DocumentationViewRequest(target, project.root.toUri()))))
            HttpClient.newHttpClient().use { client ->
                assertEquals(Result.Success(Unit), operation.cancel())
                val response = fetch(client, view.url)
                assertEquals(HTTP_OK, response.statusCode())
                assertTrue(response.body().contains("Sarga Docs"))
                assertEquals(Result.Success(Unit), adapter.closeDocs(view))
                awaitClosed(client, view.url)
                assertEquals(HTTP_OK, fetch(client, second.url).statusCode())
                adapter.close(target.workspace)
                awaitClosed(client, second.url)
                assertEquals(Result.Success(Unit), language.closeDocs(second))
                assertEquals(Result.Success(Unit), adapter.closeDocs(view))
            }
        }
    }

    @Test
    fun retainsTheNativeMissingPlanDiagnosticAndRejectsAnExternalDocumentationRoot() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        SargaSdkAdapter().use { adapter ->
            val noPlan = terminal(adapter.browseDocs(DocumentationViewRequest(target, project.root.toUri())))
            val missing = (noPlan as Result.Failure).diagnostics.single()
            assertEquals("sdk.docs", missing.code)
            assertTrue(missing.message.contains("No documentation plans"), missing.message)
            assertTrue(missing.message.contains("generateDocs"), missing.message)

            val external = terminal(adapter.browseDocs(DocumentationViewRequest(target, root.toUri())))
            val rejected = (external as Result.Failure).diagnostics.single()
            assertEquals("sdk.operation", rejected.code)
            assertTrue(rejected.message.contains("existing module directory"), rejected.message)

            val file = project.root.resolve("sarga.build.json").toUri()
            val invalidModule = terminal(adapter.browseDocs(DocumentationViewRequest(target, file)))
            assertEquals("sdk.operation", (invalidModule as Result.Failure).diagnostics.single().code)
            assertTrue(
                invalidModule.diagnostics
                    .single()
                    .message
                    .contains("existing module directory"),
            )

            val language = value(adapter.bind(target)).language
            val stale = target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1))
            val otherRevision = terminal(language.browseDocs(DocumentationViewRequest(stale)))
            assertEquals("sdk.workspace", (otherRevision as Result.Failure).diagnostics.single().code)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun rejectsInvalidDocumentationAddressesAndStopsTheNativeServer() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-documentation-reply.sh")
        val target = project.initialize().copy(sdk = launcher.toString())
        val fault = launcher.resolveSibling("fault")
        val address = launcher.resolveSibling("native-address")
        project.generateDocumentation()

        SargaSdkAdapter().use { adapter ->
            HttpClient.newHttpClient().use { client ->
                val request = DocumentationViewRequest(target)
                for (mode in listOf("remote-address", "unusable-port", "credentials", "wrong-scheme", "invalid-uri")) {
                    Files.deleteIfExists(address)
                    Files.writeString(fault, mode)
                    val result = terminal(adapter.browseDocs(request)) as Result.Failure
                    val diagnostic = result.diagnostics.single()
                    assertEquals("sdk.docs", diagnostic.code)
                    if (mode == "invalid-uri") {
                        assertTrue(diagnostic.message.contains("IPv6"), diagnostic.message)
                    } else {
                        assertTrue(diagnostic.message.contains("valid HTTP loopback address"), diagnostic.message)
                    }
                    awaitClosed(client, URI(Files.readString(address).trim()))
                }

                Files.delete(fault)
                val recovered = value(terminal(adapter.browseDocs(request)))
                assertEquals(HTTP_OK, fetch(client, recovered.url).statusCode())
                assertEquals(Result.Success(Unit), adapter.closeDocs(recovered))
                awaitClosed(client, recovered.url)
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun explainsWhenTheNativeDocumentationCommandExitsWithoutAnAddressOrErrorText() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-documentation-reply.sh")
        val target = project.initialize().copy(sdk = launcher.toString())
        Files.writeString(launcher.resolveSibling("fault"), "silent-failure")
        SargaSdkAdapter().use { adapter ->
            val result = terminal(adapter.browseDocs(DocumentationViewRequest(target))) as Result.Failure
            val diagnostic = result.diagnostics.single()
            assertEquals("sdk.docs", diagnostic.code)
            assertEquals("Sarga did not publish a documentation site.", diagnostic.message)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun reportsAnUnavailableDocumentationCommandWithoutStartingAView() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-documentation-reply.sh")
        val target = project.initialize().copy(sdk = launcher.toString())
        Files.writeString(launcher.resolveSibling("fault"), "missing-docs-command")

        SargaSdkAdapter().use { adapter ->
            val operation = adapter.browseDocs(DocumentationViewRequest(target))
            val failure = terminal(operation) as Result.Failure
            val diagnostic = failure.diagnostics.single()
            assertEquals("sdk.unsupported", diagnostic.code)
            assertTrue(diagnostic.message.contains("documentation browser"), diagnostic.message)
            assertTrue(
                operation.events().use { events ->
                    events.allMatch { it.outputs.isEmpty() && it.snapshot == null }
                },
            )
            assertTrue("modules list" in value(adapter.capabilities(target)).available)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun cancellingBeforeTheViewIsPublishedStopsItsNativeServer() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-documentation-reply.sh")
        val target = project.initialize().copy(sdk = launcher.toString())
        val fault = launcher.resolveSibling("fault")
        val address = launcher.resolveSibling("native-address")
        project.generateDocumentation()
        Files.writeString(fault, "hold-address")

        SargaSdkAdapter().use { adapter ->
            HttpClient.newHttpClient().use { client ->
                val operation = adapter.browseDocs(DocumentationViewRequest(target))
                val native =
                    assertTimeoutPreemptively<URI>(OPEN_TIMEOUT) {
                        while (!Files.exists(address) ||
                            !Files.readString(address).endsWith("\n")
                        ) {
                            Thread.sleep(POLL_MILLIS)
                        }
                        URI(Files.readString(address).trim())
                    }
                assertEquals(HTTP_OK, fetch(client, native).statusCode())
                assertEquals(Result.Success(Unit), operation.cancel())
                val failure = terminal(operation) as Result.Failure
                assertEquals("sdk.cancelled", failure.diagnostics.single().code)
                assertEquals(OperationPhase.CANCELLED, operation.events().use { it.toList().last().phase })
                awaitClosed(client, native)

                Files.delete(fault)
                val reopened = value(terminal(adapter.browseDocs(DocumentationViewRequest(target))))
                assertEquals(HTTP_OK, fetch(client, reopened.url).statusCode())
                assertEquals(Result.Success(Unit), adapter.closeDocs(reopened))
            }
        }
    }

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        assertTimeoutPreemptively<Result<T>>(OPEN_TIMEOUT) {
            operation.events().use { checkNotNull(it.toList().last().terminal) }
        }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun fetch(
        client: HttpClient,
        address: URI,
    ): HttpResponse<String> =
        client.send(
            HttpRequest.newBuilder(address).timeout(REQUEST_TIMEOUT).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun reachable(
        client: HttpClient,
        address: URI,
    ): Boolean =
        try {
            fetch(client, address)
            true
        } catch (_: IOException) {
            false
        }

    private fun awaitClosed(
        client: HttpClient,
        address: URI,
    ) {
        assertTimeoutPreemptively(CLOSE_TIMEOUT) {
            while (reachable(client, address)) Thread.sleep(POLL_MILLIS)
        }
    }

    private companion object {
        val OPEN_TIMEOUT: Duration = Duration.ofSeconds(75)
        val CLOSE_TIMEOUT: Duration = Duration.ofSeconds(8)
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(2)
        const val POLL_MILLIS = 30L
    }
}
