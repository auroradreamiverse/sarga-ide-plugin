package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SargaSdkStarterIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun preparesTheSdkProjectSourcesAndGradleWrapperWithoutWritingToTheWorkspace() {
        val request = request()
        SargaSdkAdapter().use { adapter ->
            val target = TargetRef(request.workspace, ":", "main", request.sdk, "starter", request.dialect)
            val project = (adapter.bind(target) as Result.Success).value.project
            val result = project.prepareScaffold(request)
            val starter =
                when (result) {
                    is Result.Success -> result.value
                    is Result.Failure -> error(result.diagnostics.joinToString { it.message })
                }
            val files = starter.associateBy { it.relativePath }
            val build = files.getValue("build.gradle.kts")
            val wrapper = files.getValue("gradle/wrapper/gradle-wrapper.jar")

            assertTrue(
                build.content
                    .toByteArray()
                    .decodeToString()
                    .contains("alias(libs.plugins.sarga)"),
            )
            assertFalse(build.executable)
            assertTrue("src/main/sarga/example/Main.sarga" in files)
            assertTrue("src/test/sarga/example/Smoke.sarga" in files)
            assertTrue("gradlew" in files && "gradlew.bat" in files)
            ZipInputStream(ByteArrayInputStream(wrapper.content.toByteArray())).use { jar ->
                val entries = generateSequence { jar.nextEntry }
                assertTrue(entries.any { it.name == "org/gradle/wrapper/GradleWrapperMain.class" })
            }
            assertEquals(0L, Files.list(root).use { it.count() })
        }
    }

    @Test
    @EnabledOnOs(OS.MAC, OS.LINUX)
    fun compilesTheUnchangedDefaultModelThroughPublishedDeclarationsAndTheSdk() {
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val project = root.resolve("unchanged")
        val init = ProcessBuilder(sdk, "init", project.toString())
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(root.resolve("starter-init.log").toFile()).start()
        requireExit(init, root.resolve("starter-init.log"))
        val source = project.resolve("src/main/sarga/example/Main.sarga")
        val original = Files.readAllBytes(source)
        val declarations = """
            {"schemaVersion":1,"projects":[{"projectPath":":","directory":""}],
             "targets":[{"id":":main","kind":"MODEL","providerClass":"example.MainModel"},
                        {"id":":smoke","kind":"TEST","testMainClass":"example.SmokeKt"}]}
        """.trimIndent()
        val authored = Files.writeString(project.resolve("declarations.json"), declarations)
        publishStarterDeclarations(sdk, project.toRealPath(), authored)
        val workspace = WorkspaceRef("unchanged-starter", project.toUri(), 1)
        val target = TargetRef(workspace, ":", "main", sdk, "reviewed", SourceDialect.KOTLIN)
        SargaSdkAdapter().use { adapter ->
            val build = requireSuccess(adapter.bind(target)).build
            val action = requireSuccess(build.actions(target)).single { it.id == "compile" }
            val grant = ActionGrant(workspace, action.id, true, action.selectionFingerprint, "approve unchanged starter compile")
            val request = BuildRequest(target, action.variant, action.roles.single(), action.platform, action.architecture,
                action.profile, action.id, grant, action)
            val events = build.build(request).events().use { it.toList() }
            assertEquals(OperationPhase.COMPLETED, events.last().phase, events.last().diagnostics.toString())
            val archive = events.flatMap { it.outputs }.distinct().single { it.format == "jvm-class-archive" }
            assertTrue(Files.isRegularFile(Path.of(archive.uri)))
            ZipInputStream(Files.newInputStream(Path.of(archive.uri))).use { zip ->
                assertTrue(generateSequence { zip.nextEntry }.any { it.name == "example/MainModel.class" })
            }
        }
        assertTrue(original.contentEquals(Files.readAllBytes(source)))
    }

    private fun publishStarterDeclarations(sdk: String, project: Path, source: Path) {
        val json = ObjectMapper()
        val name = "starter-" + UUID.randomUUID()
        val errors = root.resolve("starter-host.log")
        val host = ProcessBuilder(sdk, "-C", project.toString(), "ide", "serve", "--session", name)
            .redirectError(errors.toFile()).start()
        try {
            val reader = host.inputStream.bufferedReader()
            val ready = java.util.concurrent.FutureTask { reader.readLine() }
            Thread.startVirtualThread(ready)
            val session = json.readTree(checkNotNull(ready.get(30, TimeUnit.SECONDS)))
            val scope = mapOf("workspaceUri" to project.toUri().toASCIIString(),
                "sdkRevision" to session.required("sdkRevision").asText(), "dialect" to "kotlin")
            fun exchange(operation: String, input: Map<String, Any>, stream: Boolean = false): JsonNode {
                val command = listOf(sdk, "-C", project.toString(), "ide", "request", "--session", name) +
                    if (stream) listOf("--events") else emptyList()
                val out = root.resolve("starter-$operation.json")
                val child = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile()).start()
                child.outputStream.use { json.writeValue(it, mapOf("schemaVersion" to 1,
                    "requestId" to UUID.randomUUID().toString(), "operation" to operation, "scope" to scope, "payload" to input)) }
                requireExit(child, out)
                val response = Files.readAllLines(out).filter(String::isNotBlank).map { json.readTree(it) }.last()
                assertEquals(if (operation == "project.apply") "accepted" else "ok", response.required("status").asText(),
                    response.toString())
                return response
            }
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)))
            val plan = exchange("project.plan", mapOf("selection" to mapOf("kind" to "publishDeclarations",
                "sourcePath" to source.fileName.toString(), "expectedDigest" to digest))).required("result")
            val operation = exchange("project.apply", mapOf("review" to mapOf("planId" to plan.required("planId").asText(),
                "planRevision" to plan.required("planRevision").asText(), "authorizationRef" to UUID.randomUUID().toString())))
            exchange("operation.observe", mapOf("operation" to operation.required("result")), stream = true)
            assertTrue(Files.isRegularFile(project.resolve("sarga.project.json")))
        } finally {
            host.destroy()
            if (!host.waitFor(5, TimeUnit.SECONDS)) host.destroyForcibly()
        }
    }

    private fun requireExit(process: Process, log: Path) {
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), "Starter command exceeded its test budget.")
            assertEquals(0, process.exitValue(), Files.readString(log))
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun <T> requireSuccess(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

    @Test
    fun explainsAnInvalidStarterNameAndAnUnavailableSelectedSdk() {
        val request = request()
        SargaSdkAdapter().use { adapter ->
            val invalid = adapter.prepareScaffold(request.copy(name = "Gallery Preview")) as Result.Failure
            assertEquals("sdk.init", invalid.diagnostics.single().code)
            assertEquals("Invalid Sarga starter name.", invalid.diagnostics.single().message)

            val missing = root.resolve("missing-sdk")
            val unavailable = adapter.prepareScaffold(request.copy(sdk = missing.toString())) as Result.Failure
            assertEquals("sdk.init", unavailable.diagnostics.single().code)
            assertTrue(
                unavailable.diagnostics
                    .single()
                    .message
                    .contains("Sarga SDK is not executable"),
            )
            assertEquals(0L, Files.list(root).use { it.count() })
        }
    }

    @Test
    fun usesTheBoundWorkspaceLifecycleForStarterInitialization() {
        val request = request()
        val target = TargetRef(request.workspace, ":", "main", request.sdk, "starter", request.dialect)
        SargaSdkAdapter().use { adapter ->
            val project = (adapter.bind(target) as Result.Success).value.project
            val stale = request.copy(workspace = request.workspace.copy(revision = request.workspace.revision + 1))
            val foreign = project.prepareScaffold(stale) as Result.Failure
            assertEquals("sdk.workspace", foreign.diagnostics.single().code)

            adapter.close(request.workspace)
            val released = project.prepareScaffold(request) as Result.Failure
            assertEquals("sdk.init", released.diagnostics.single().code)
            assertEquals("The Sarga SDK workspace connection is closed.", released.diagnostics.single().message)

            val reopened = (adapter.bind(target) as Result.Success).value.project
            val starter = (reopened.prepareScaffold(request) as Result.Success).value
            assertTrue(starter.any { it.relativePath == "gradle/wrapper/gradle-wrapper.jar" })
            assertEquals(0L, Files.list(root).use { it.count() })
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun reportsAnInitializerExitCodeWithoutWritingAProject() {
        val executable = listOf("/usr/bin/false", "/bin/false").map(Path::of).first(Files::isExecutable)
        val selected = request().copy(sdk = executable.toString())
        SargaSdkAdapter().use { adapter ->
            val failure = adapter.prepareScaffold(selected) as Result.Failure
            val diagnostic = failure.diagnostics.single()
            assertEquals("sdk.init", diagnostic.code)
            assertEquals("The Sarga SDK initializer exited with code 1.", diagnostic.message)
            assertEquals(0L, Files.list(root).use { it.count() })
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["native-stderr", "native-stdout"])
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun keepsTheNativeConflictDiagnosticAndCleansTheScratchProject(mode: String) {
        val launcher = starterLauncher(mode)
        SargaSdkAdapter().use { adapter ->
            val result = adapter.prepareScaffold(request().copy(sdk = launcher.toString())) as Result.Failure
            val diagnostic = result.diagnostics.single()
            assertEquals("sdk.init", diagnostic.code)
            assertTrue(diagnostic.message.contains("The project destination already exists"), diagnostic.message)
            assertScratchRemoved(launcher)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["missing-project", "transient-project"])
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun rejectsAnInitializerReplyWithoutAuthoredProjectFiles(mode: String) {
        val launcher = starterLauncher(mode)
        val expected =
            if (mode == "missing-project") {
                "The SDK initializer produced no project directory."
            } else {
                "The SDK initializer produced no authored project files."
            }
        SargaSdkAdapter().use { adapter ->
            val result = adapter.prepareScaffold(request().copy(sdk = launcher.toString())) as Result.Failure
            val diagnostic = result.diagnostics.single()
            assertEquals("sdk.init", diagnostic.code)
            assertEquals(expected, diagnostic.message)
            assertScratchRemoved(launcher)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun preservesTheWrapperModeAndExcludesTransientFilesAndLinks(executable: Boolean) {
        val launcher = starterLauncher(if (executable) "transient-files" else "nonexecutable-wrapper")
        SargaSdkAdapter().use { adapter ->
            val result = adapter.prepareScaffold(request().copy(sdk = launcher.toString())) as Result.Success
            val files = result.value.associateBy { it.relativePath }
            assertEquals(executable, files.getValue("gradlew").executable)
            assertFalse(files.getValue("gradlew.bat").executable)
            assertTrue("build.gradle.kts" in files)
            assertTrue(files.keys.none { it.startsWith(".sarga/") || it == "linked.gradle.kts" })
            assertScratchRemoved(launcher)
        }
    }

    private fun starterLauncher(mode: String): Path {
        val launcher = writeSdkLauncher(root, "/sdk-starter-reply.sh")
        Files.writeString(launcher.resolveSibling("fault"), mode)
        return launcher
    }

    private fun assertScratchRemoved(launcher: Path) {
        val scratch = Path.of(Files.readString(launcher.resolveSibling("starter-scratch")).trim())
        assertFalse(Files.exists(scratch))
        assertFalse(Files.exists(root.resolve("gallery")))
    }

    private fun request(): ScaffoldRequest =
        ScaffoldRequest(
            workspace = WorkspaceRef("gallery", root.toRealPath().toUri(), 1L),
            parent = root.toUri(),
            name = "gallery",
            kind = "project",
            sdk = System.getenv("SARGA_SDK_EXECUTABLE"),
            dialect = SourceDialect.KOTLIN,
            starter = null,
            modules = emptyList(),
            capabilities = emptySet(),
            targets = emptyList(),
            wrapper = true,
        )
}
