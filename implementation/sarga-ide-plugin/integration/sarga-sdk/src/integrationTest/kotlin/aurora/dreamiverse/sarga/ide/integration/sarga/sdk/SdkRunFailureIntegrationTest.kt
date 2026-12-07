package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkRunFailureIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun linksTheNativeFailureToItsOutputLogWhenStderrIsEmpty() {
        val project = InstalledSdkProject(root)
        val target = selectSdk(project, "stdout-failure")
        val selected = sdkLocalLaunchRequest(target).copy(build = sdkStarterWrapperArchive(project.root, target))

        SargaSdkAdapter().use { adapter ->
            val operation = adapter.launch(value(adapter.resolve(selected)), selected.grant)
            val events = operation.events().use { it.toList() }
            val terminal = events.last()
            val diagnostic = (terminal.terminal as Result.Failure).diagnostics.single()
            assertEquals("sdk.command", diagnostic.code)
            assertWrapperLaunchFailed(diagnostic.message)
            val output = Path.of(checkNotNull(diagnostic.log).uri)
            assertEquals("stdout.log", output.fileName.toString())
            assertWrapperLaunchFailed(Files.readString(output))
            assertEquals(0L, Files.size(output.resolveSibling("stderr.log")))
            assertTrue(Files.notExists(output.resolveSibling("selected.jar")))
        }
    }

    @Test
    fun reportsTheNativeExitStatusWhenBothLogsAreEmpty() {
        val project = InstalledSdkProject(root)
        val target = selectSdk(project, "silent-failure")
        val selected = sdkLocalLaunchRequest(target).copy(build = sdkStarterWrapperArchive(project.root, target))

        SargaSdkAdapter().use { adapter ->
            val operation = adapter.launch(value(adapter.resolve(selected)), selected.grant)
            val events = operation.events().use { it.toList() }
            val diagnostic = (events.last().terminal as Result.Failure).diagnostics.single()
            assertEquals("sdk.command", diagnostic.code)
            val statusFile = Path.of(target.sdk).resolveSibling("native-exit-status")
            val exitCode = Files.readString(statusFile).trim().toInt()
            assertTrue(exitCode != 0)
            assertEquals("Sarga exited with code $exitCode for :main.", diagnostic.message)
            assertNull(diagnostic.log)
            val logs = checkNotNull(events.single { it.stage == "process-exited" }.snapshot).logs
            assertEquals(setOf("stdout.log", "stderr.log"), logs.map { Path.of(it.uri).fileName.toString() }.toSet())
            assertTrue(logs.all { Files.size(Path.of(it.uri)) == 0L })
        }
    }

    @Test
    fun preservesTheNativeFailureWhenTheOtherRunLogIsMoved() {
        val project = InstalledSdkProject(root)
        val target = selectSdk(project, "relocated-run-log")
        val selected = sdkLocalLaunchRequest(target).copy(build = sdkStarterWrapperArchive(project.root, target))

        SargaSdkAdapter().use { adapter ->
            val operation = adapter.launch(value(adapter.resolve(selected)), selected.grant)
            val events = operation.events().use { it.toList() }
            val diagnostic = (events.last().terminal as Result.Failure).diagnostics.single()
            assertEquals("sdk.command", diagnostic.code)
            assertWrapperLaunchFailed(diagnostic.message)
            val stderr = checkNotNull(diagnostic.log)
            assertEquals("stderr.log", Path.of(stderr.uri).fileName.toString())
            val receipt = checkNotNull(events.single { it.stage == "process-exited" }.snapshot)
            assertEquals(listOf(stderr), receipt.logs)
            assertTrue(Files.isRegularFile(Path.of(target.sdk).resolveSibling("relocated-stdout.log")))
        }
    }

    @Test
    fun offersNoDestinationsWhenTheSelectedSdkDoesNotAdvertiseRun() {
        val project = InstalledSdkProject(root)
        val target = selectSdk(project, "missing-run-command")
        val selected = sdkLocalLaunchRequest(target)

        SargaSdkAdapter().use { adapter ->
            assertEquals("sdk.unsupported", failure(adapter.destinations(target)))
            assertEquals("sdk.unsupported", failure(adapter.resolve(selected)))
            assertTrue("modules list" in value(adapter.capabilities(target)).available)
        }
    }

    private fun selectSdk(
        project: InstalledSdkProject,
        mode: String,
    ): TargetRef {
        val launcher = writeSdkLauncher(root, "/sdk-run-reply.sh")
        Files.writeString(launcher.resolveSibling("fault"), mode)
        return project.initialize().copy(sdk = launcher.toString())
    }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private fun assertWrapperLaunchFailed(message: String) {
        val missingPlanIndex = "JAR has no Sarga plan index" in message
        val reportsMissingWrapperProperties = "Wrapper properties file" in message && "selected.properties" in message
        assertTrue(missingPlanIndex || reportsMissingWrapperProperties, message)
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
