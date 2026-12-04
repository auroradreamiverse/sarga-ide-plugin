package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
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
    fun keepsAReviewedStarterPlanInTheSdkSessionThatCreatedIt() {
        val parent = Files.createDirectory(root.resolve("productions")).toRealPath()
        val request = request().copy(parent = parent.toUri())
        val query =
            ScaffoldStarterQuery(request.workspace, request.parent, request.kind, request.sdk, request.dialect)

        SargaSdkAdapter().use { adapter ->
            val scaffolding = adapter.nativeScaffolding
            val starter = (scaffolding.starters(query) as Result.Success).value.single { it.id == "model-test" }
            val choose = request.copy(selectedStarter = starter)
            val plan = (scaffolding.preview(choose) as Result.Success).value
            val destination = parent.resolve(request.name)
            val approval = ActionGrant(request.workspace, "project.create", true, plan.fingerprint, "approved")
            val review = checkNotNull(plan.review)

            assertEquals(destination.toUri(), plan.destination)
            assertEquals(listOf(":main", ":smoke"), review.registrations.single().targetIds)
            assertFalse(Files.exists(destination))
            val modified = plan.copy(destination = parent.resolve("other-gallery").toUri())
            val mismatch = scaffolding.apply(modified, approval) as Result.Failure
            assertEquals("sdk.project-review", mismatch.diagnostics.single().code)
            assertFalse(Files.exists(Path.of(modified.destination)))

            adapter.close(request.workspace)
            val closed = scaffolding.apply(plan, approval) as Result.Failure
            assertEquals("sdk.project-review", closed.diagnostics.single().code)
            assertFalse(Files.exists(destination))

            val fresh = (scaffolding.preview(choose) as Result.Success).value
            val created = scaffolding.apply(fresh, approval.copy(selectionFingerprint = fresh.fingerprint))
            assertEquals(fresh.destination, (created as Result.Success).value)
            assertTrue(Files.isExecutable(destination.resolve("gradlew")))
            for (file in checkNotNull(fresh.review).files) {
                assertEquals(file.after.digest, sdkFixtureDigest(Path.of(file.path)))
            }
        }
    }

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

    private fun request(): ScaffoldRequest = sdkModelStarterRequest(root)
}

internal fun sdkModelStarterRequest(root: Path): ScaffoldRequest =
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
