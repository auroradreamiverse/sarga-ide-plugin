package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.google.gson.Gson
import com.google.gson.JsonParser
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.services.LanguageServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_LSP_APPLICATION", matches = ".+")
class LanguageServerStdioIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun launchesThePackagedLanguageServerAndShutsDownCleanly() =
        runServer(expectedExit = 0) { server ->
            val params = initialize(sandbox.toRealPath())
            val result = server.initialize(params).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals("Sarga", result.serverInfo.name)
            assertEquals("utf-16", result.capabilities.positionEncoding)
            server.initialized(InitializedParams())
            server.shutdown().get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            server.exit()
        }

    @Test
    fun exitsWithFailureWhenTheClientSkipsShutdown() =
        runServer(expectedExit = 1) { server ->
            val plain = server.initialize(InitializeParams()).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertNull(plain.capabilities.completionProvider)
            assertNull(plain.capabilities.semanticTokensProvider)
            server.initialized(InitializedParams())
            server.exit()
        }

    @Test
    fun discoversRepositoryProjectsOverPackagedStdioWithoutPreparingGradle() {
        val repo = Files.createDirectory(sandbox.resolve("repo")).toRealPath()
        val animation = Files.createDirectory(repo.resolve("animation"))
        val desktop = Files.createDirectory(repo.resolve("desktop"))
        Files.writeString(animation.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        Files.writeString(desktop.resolve("gradle.properties"), "sarga.dialect=java\n")
        val unrelated = Files.createDirectory(repo.resolve("other"))
        Files.writeString(unrelated.resolve("build.gradle.kts"), "error(\"Unrelated build was evaluated.\")\n")
        val editor = Editor()

        runServer(expectedExit = 0, editor = editor) { server ->
            val initialized = server.initialize(initialize(repo)).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val capabilities = Gson().toJsonTree(initialized.capabilities.experimental).asJsonObject
            val catalogues = capabilities.getAsJsonObject("catalogues").asMap().mapValues { it.value.asString }
            val manifest =
                checkNotNull(javaClass.getResourceAsStream("/catalogue/catalogue-manifest.json")).bufferedReader().use {
                    JsonParser.parseReader(it).asJsonObject.getAsJsonObject("dialects")
                }
            val expected =
                SourceDialect.entries.associate {
                    it.id to
                        manifest.getAsJsonObject(it.id).get("sha256").asString
                }
            assertEquals(expected, catalogues)

            server.initialized(InitializedParams())
            val projects = List(2) { checkNotNull(editor.changes.next().project) }.associateBy { it.workspace.root }
            assertEquals(SourceDialect.KOTLIN, projects.getValue(animation.toUri()).dialect)
            assertEquals(SourceDialect.JAVA, projects.getValue(desktop.toUri()).dialect)
            assertFalse(Files.exists(animation.resolve(".gradle")))
            assertFalse(Files.exists(desktop.resolve(".gradle")))
            assertFalse(Files.exists(unrelated.resolve(".gradle")))
            server.shutdown().get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            server.exit()
        }
    }

    private fun runServer(
        expectedExit: Int,
        editor: Editor = Editor(),
        exercise: (LanguageServer) -> Unit,
    ) {
        val app = Path.of(checkNotNull(System.getenv("SARGA_LSP_APPLICATION"))).toRealPath()
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val log = sandbox.resolve("language-server.stderr")
        val command =
            listOf(java.toString(), "-cp", app.resolve("lib/*").toString(), LanguageServerMain::class.java.name)
        val child = ProcessBuilder(command).directory(sandbox.toFile()).redirectError(log.toFile()).start()
        try {
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val launcher =
                    Launcher
                        .Builder<LanguageServer>()
                        .setLocalService(editor)
                        .setRemoteInterface(LanguageServer::class.java)
                        .setInput(child.inputStream)
                        .setOutput(child.outputStream)
                        .setExecutorService(executor)
                        .create()
                val listener = launcher.startListening()
                try {
                    exercise(launcher.remoteProxy)
                    assertTrue(child.waitFor(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { Files.readString(log) }
                    assertEquals(expectedExit, child.exitValue()) { Files.readString(log) }
                } finally {
                    child.outputStream.close()
                    listener.cancel(true)
                    if (child.isAlive) child.destroyForcibly()
                }
            }
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }
}

private const val PROTOCOL_TIMEOUT_SECONDS = 20L
