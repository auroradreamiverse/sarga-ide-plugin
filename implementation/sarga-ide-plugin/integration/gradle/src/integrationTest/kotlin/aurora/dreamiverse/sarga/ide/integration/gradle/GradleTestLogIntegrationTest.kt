package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class GradleTestLogIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun preservesTheBuildFailureWhenTheTestRemovesStderr() {
        val events = runTestTask("discardStderr")
        val terminal = events.last()
        val failure = terminal.terminal as Result.Failure
        val diagnostic = failure.diagnostics.single()
        val logs = events.single { it.stage == "gradle.test-log" }.outputs

        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals("gradle.task-failed", diagnostic.code)
        assertTrue(diagnostic.message.contains("Could not execute build"), diagnostic.message)
        val stdout = Path.of(logs.single().uri)
        assertEquals("stdout.log", stdout.fileName.toString())
        assertTrue(Files.readString(stdout).contains("Checking gallery lighting"))
    }

    @Test
    fun reportsAnUnreadableLogAfterTheTestSucceeds() {
        val events = runTestTask("restrictStdout")
        val logs = events.single { it.stage == "gradle.test-log" }
        val diagnostic = logs.diagnostics.single()

        assertEquals("gradle.log-read", diagnostic.code)
        assertTrue(diagnostic.message.endsWith("stdout.log"), diagnostic.message)
        assertTrue(logs.outputs.isEmpty())
        assertEquals(OperationPhase.COMPLETED, events.last().phase)
        assertTrue(events.last().terminal is Result.Success)
    }

    private fun runTestTask(logHandling: String): List<OperationEvent<BuildOutput>> {
        Files.writeString(root.resolve("settings.gradle"), "rootProject.name = 'lighting'")
        Files.writeString(root.resolve("build.gradle"), buildScript)
        val workspace = WorkspaceRef("lighting", root.toRealPath().toUri(), 1L)
        val importGrant = ActionGrant(workspace, "gradle.import", true, "", "reviewed import")
        GradleAdapter().use { adapter ->
            val terminal = adapter.readModel(workspace, importGrant).events().use { it.toList().last().terminal }
            val target =
                (terminal as Result.Success)
                    .value.project.targets
                    .single()
                    .ref
            val task = ":sargaTest__lighting"
            val testGrant = ActionGrant(workspace, task, true, target.graphFingerprint, "reviewed test")
            val request = GradleTaskRequest(target, task, listOf("-PlogHandling=$logHandling"), testGrant)
            return adapter.invoke(request).events().use { it.toList() }
        }
    }

    private companion object {
        val buildScript =
            """
            import java.nio.file.Files

            tasks.register('sargaCompile__lighting')
            tasks.register('sargaTest__lighting') {
                doLast {
                    println 'Checking gallery lighting'
                    def logs = file('build/sarga/ide/test-runs').listFiles().first()
                    if (project.findProperty('logHandling') == 'discardStderr') {
                        Files.delete(logs.toPath().resolve('stderr.log'))
                        throw new GradleException('Lighting validation failed')
                    }
                    Files.setPosixFilePermissions(logs.toPath().resolve('stdout.log'), Set.of())
                }
            }
            """.trimIndent()
    }
}
