package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
class TestingServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun discoversAuthoredSmokeTestAndPreservesGradleEvidence() {
        val project = root.resolve("smoke-studio")
        prepare(project)
        val workspace = WorkspaceRef("smoke", project.toUri(), 1)
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val approval = ActionGrant(workspace, "gradle.import", true, "", "approved")
                val model =
                    success(
                        gradle
                            .readModel(
                                workspace,
                                approval,
                            ).events()
                            .use { checkNotNull(it.toList().last().terminal) },
                    )
                val smoke =
                    model.project.targets
                        .single { it.ref.target == "smoke" }
                        .ref
                val main =
                    model.project.targets
                        .single { it.ref.target == "main" }
                        .ref
                val service = TestingService(success(sdk.bind(smoke)).testing, gradle)
                assertTrue(success(service.discover(main)).isEmpty())
                val test = success(service.discover(smoke)).single { it.gradleTask != null }
                assertEquals(":sargaTest__smoke", test.gradleTask)

                val grant = ActionGrant(workspace, "testing.run", true, smoke.graphFingerprint, "approved")
                val operation = service.run(TestRunRequest(listOf(test), null, emptyList(), grant))
                val events = operation.events().use { it.toList() }
                val result = success(checkNotNull(events.last().terminal)).cases.single()
                assertEquals("unreported", result.status)
                assertEquals(OperationPhase.COMPLETED, result.taskPhase)
                assertNotNull(result.duration)
                assertTrue(result.diagnostics.any { it.code == "testing.report-unavailable" })
                assertTrue(result.evidence.any { it.format == "log" && Files.isRegularFile(Path.of(it.uri)) })
                assertTrue(result.evidence.all { it.producer == operation.id })
                assertFalse(events.any { it.stage.endsWith(":sargaTest__main") })

                val unauthorised = service.rerun(result, grant.copy(trusted = false))
                val refused = unauthorised.events().use { it.toList().single().terminal } as Result.Failure
                assertEquals("testing.unapproved", refused.diagnostics.single().code)
            }
        }
    }

    private fun prepare(project: Path) {
        val log = root.resolve("init.log")
        val sdk = ProcessBuilder(System.getenv("SARGA_SDK_EXECUTABLE"), "init", project.toString())
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(sdk.waitFor(90, TimeUnit.SECONDS))
            assertEquals(0, sdk.exitValue(), Files.readString(log))
        } finally {
            if (sdk.isAlive) sdk.destroyForcibly()
        }
        val main = project.resolve("src/main/sarga/example/Main.sarga")
        val model =
            Files.readString(main).replace(
                "aurora.dreamiverse.sarga.creative.foundation.model.",
                "aurora.dreamiverse.sarga.libraries.foundation.model.",
            )
        Files.writeString(main, model)
        Files.writeString(
            project.resolve("src/test/sarga/example/Smoke.sarga"),
            """
            package example

            import aurora.dreamiverse.sarga.libraries.foundation.quantities.model.Length

            fun main() {
                val viewportWidth = Length.centimeters(250.0)
                check(viewportWidth.inMeters() == 2.5) { "Incorrect viewport width in metres." }
            }
            """.trimIndent(),
        )
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
