package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class ProjectModelServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `imports a multi-module project and rebinds the project and source targets after a dialect change`() {
        val source = writeProject()
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val open = success(project.open(root.toUri()))
                assertEquals(SourceDialect.KOTLIN, open.dialect)
                assertEquals(open, success(project.open(root.resolve(".").toUri())))
                assertTrue(open.targets.isEmpty())
                val unapproved = last(project.refresh(open.workspace, grant(open.workspace).copy(trusted = false)))
                assertInstanceOf(Result.Failure::class.java, unapproved)

                val load = project.refresh(open.workspace, grant(open.workspace))
                val events = load.events().use { it.toList() }
                assertEquals(events.indices.map(Int::toLong), events.map { it.sequence })
                assertTrue(events.all { it.operationId == load.id })
                assertEquals(OperationPhase.COMPLETED, events.last().phase)
                val imported = success(checkNotNull(events.last().terminal))
                assertEquals(setOf(":art", ":game"), imported.targets.map { it.ref.module }.toSet())
                val target = success(project.forSource(imported.workspace, source.toUri())).single().ref
                assertEquals(":art", target.module)
                assertTrue(success(project.forSource(imported.workspace, source.parent.resolveSibling("sargax/A.sarga").toUri())).isEmpty())
                val selected = success(project.select(target))
                assertTrue("gradle" in selected.capabilities.available)
                assertEquals(target, success(project.current(imported.workspace)).active)

                settings("java")
                val java = success(last(project.refresh(imported.workspace, grant(imported.workspace))))
                assertEquals(SourceDialect.JAVA, java.dialect)
                assertTrue(java.targets.all { it.ref.dialect == SourceDialect.JAVA })
                assertEquals(":art", java.active?.module)
                assertInstanceOf(Result.Failure::class.java, project.select(target))
                assertInstanceOf(Result.Failure::class.java, project.current(imported.workspace))

                settings("mixed")
                val failed = last(project.refresh(java.workspace, grant(java.workspace)))
                assertInstanceOf(Result.Failure::class.java, failed)
                val previous = success(project.current(java.workspace))
                assertEquals(java.targets, previous.targets)
                assertTrue(previous.problems.single().message.contains("sarga.dialect"))

                project.close(open.workspace)
                assertInstanceOf(Result.Failure::class.java, project.current(java.workspace))
                settings("kotlin")
                assertNotEquals(open.workspace.id, success(project.open(root.toUri())).workspace.id)
            }
        }
    }

    @Test
    fun `reports invalid settings during open and accepts the legacy Kotlin default`() {
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                assertInstanceOf(Result.Failure::class.java, project.open(root.resolve("missing").toUri()))
                settings("invalid")
                assertInstanceOf(Result.Failure::class.java, project.open(root.toUri()))
                Files.delete(root.resolve("gradle.properties"))
                assertEquals(SourceDialect.KOTLIN, success(project.open(root.toUri())).dialect)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun preservesStarterTargetKindsAndPinsNativeBuildActionsToTheSelectedTarget() {
        val folder = initializeStarter()
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val workspace = success(project.open(folder.toUri())).workspace
                val imported = success(last(project.refresh(workspace, grant(workspace))))
                val main = imported.targets.single { it.ref.target == "main" }
                val tests = imported.targets.single { it.ref.target == "smoke" }
                assertEquals("MODEL", main.kind)
                assertEquals("TEST", tests.kind)
                assertEquals(false, main.resourceOnly)
                assertTrue(main.buildActions.isEmpty())

                val selected = success(project.select(main.ref))
                val compile = selected.buildActions.single { it.id == "compile" }
                assertEquals(success(sdk.actions(main.ref)), selected.buildActions)
                assertEquals(listOf("main"), compile.roles)
                assertEquals("jvm", compile.toolchain)
                assertTrue(compile.platform.isNotBlank())
                assertTrue(selected.buildActionDiagnostics.isEmpty())
                val current = success(project.current(imported.workspace))
                assertEquals(selected, current.targets.single { it.ref == main.ref })
                assertEquals(tests, current.targets.single { it.ref == tests.ref })
                assertFalse(Files.exists(folder.resolve("build/sarga/targets/main/compiled/code.jar")))
            }
        }
    }

    private fun initializeStarter(): Path {
        val executable = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val folder = root.resolve("model-starter")
        val log = root.resolve("init.log")
        val process =
            ProcessBuilder(executable, "init", folder.toString())
                .directory(root.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start()
        try {
            assertTrue(process.waitFor(SDK_START_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), Files.readString(log))
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        return folder.toRealPath()
    }

    private fun writeProject(): Path {
        val wrapper = Files.createDirectories(root.resolve("gradle/wrapper"))
        Files.copy(Path.of("../../../../gradle/wrapper/gradle-wrapper.properties"), wrapper.resolve("gradle-wrapper.properties"))
        Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"review\"\ninclude(\":art\", \":game\")\n")
        settings("kotlin")
        for (module in listOf("art", "game")) {
            val directory = Files.createDirectories(root.resolve(module))
            Files.writeString(directory.resolve("build.gradle.kts"), "tasks.register(\"sargaCompile__main\")\n")
            Files.createDirectories(directory.resolve("src/main/sarga"))
        }
        return Files.writeString(root.resolve("art/src/main/sarga/Parts.sarga"), "val parts = listOf(\"band\", \"stone\")\n")
    }

    private fun settings(dialect: String) {
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=$dialect\n")
    }

    private fun grant(workspace: WorkspaceRef): ActionGrant =
        ActionGrant(workspace, "gradle.import", true, "", "approved")

    private fun <T> last(operation: Operation<T>): Result<T> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

    private companion object {
        const val SDK_START_TIMEOUT_SECONDS = 90L
    }
}
