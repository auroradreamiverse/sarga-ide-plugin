package aurora.dreamiverse.sarga.ide.client.verification

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.verification.testing.TestingService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
class VerificationClientIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `reviews a real SDK starter test reruns the same local selection and compares its run logs`() {
        val project = root.resolve("smoke-review")
        scaffold(project)
        val workspace = WorkspaceRef("smoke-review", project.toUri(), 1)
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val approval = ActionGrant(workspace, "gradle.import", true, "", "reviewed project")
                val targets = success(terminal(gradle.readModel(workspace, approval))).project.targets
                val smoke = targets.single { it.ref.target == "smoke" }.ref
                val client = VerificationClient(TestingService(success(sdk.bind(smoke)).testing, gradle))
                val test = success(client.discover(smoke)).single { it.gradleTask != null }
                assertEquals(":sargaTest__smoke", test.gradleTask)
                assertEquals(smoke, test.target)

                val grant = ActionGrant(workspace, "testing.run", true, smoke.graphFingerprint, "approved smoke task")
                val first = client.run(TestRunRequest(listOf(test), null, emptyList(), grant))
                val firstEvents = first.events().use { it.toList() }
                val firstResult = success(checkNotNull(firstEvents.last().terminal)).cases.single()
                assertEquals("local", firstResult.destination.id)
                assertEquals("unreported", firstResult.status)
                assertEquals(OperationPhase.COMPLETED, firstResult.taskPhase)
                assertTrue(firstEvents.all { it.operationId == first.id })
                val before = firstResult.evidence.first { it.format == "log" }
                assertTrue(Files.isRegularFile(Path.of(before.uri)))
                assertEquals(first.id, before.producer)

                val declined = terminal(client.rerun(firstResult, grant.copy(trusted = false))) as Result.Failure
                assertEquals("testing.unapproved", declined.diagnostics.single().code)
                val retry = client.rerun(firstResult, grant)
                val retried = success(terminal(retry)).cases.single()
                assertEquals(firstResult.test, retried.test)
                assertEquals(firstResult.destination, retried.destination)
                val after = retried.evidence.first { it.format == "log" }
                assertEquals(retry.id, after.producer)
                assertNotEquals(before.uri, after.uri)
                val comparison = success(client.compare(ResultComparison(before, after, "test")))
                assertEquals(before, comparison.before)
                assertEquals(after, comparison.after)
                assertTrue("producer" in comparison.differences)
                assertEquals("testing.receipt-comparison", comparison.diagnostics.single().code)
            }
        }
    }

    private fun scaffold(project: Path) {
        val log = root.resolve("init.log")
        val init = ProcessBuilder(System.getenv("SARGA_SDK_EXECUTABLE"), "init", project.toString())
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(init.waitFor(90, TimeUnit.SECONDS))
            assertEquals(0, init.exitValue(), Files.readString(log))
        } finally {
            if (init.isAlive) init.destroyForcibly()
        }
        val sources = listOf("src/main/sarga/example/Main.sarga", "src/test/sarga/example/Smoke.sarga")
        for (relative in sources) {
            val source = project.resolve(relative)
            val authored =
                Files.readString(source).replace(
                    "aurora.dreamiverse.sarga.creative.foundation.",
                    "aurora.dreamiverse.sarga.libraries.foundation.",
                )
            Files.writeString(source, authored)
        }
    }

    private fun <T> terminal(operation: Operation<T>) = operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
