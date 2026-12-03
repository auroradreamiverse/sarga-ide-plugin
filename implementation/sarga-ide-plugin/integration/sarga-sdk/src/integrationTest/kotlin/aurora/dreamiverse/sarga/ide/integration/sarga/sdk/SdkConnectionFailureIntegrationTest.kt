package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationViewRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkConnectionFailureIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun preservesTheSelectedSdkFailureAcrossBuildRunAndDocumentationCommands() {
        val project = InstalledSdkProject(root)
        val installed = project.initialize()
        val missing = project.root.resolve("missing-sdk")
        val target = installed.copy(sdk = missing.toString())
        val build =
            BuildRequest(
                target,
                target.target,
                "model",
                "jvm",
                "any",
                null,
                "compile",
                grant(target, "compile"),
            )
        val launch =
            LaunchRequest(
                installed,
                null,
                "local",
                installed.target,
                null,
                null,
                emptyList(),
                emptyList(),
                false,
                grant(installed, "run"),
            )
        SargaSdkAdapter().use { adapter ->
            val review = (adapter.resolve(launch) as Result.Success).value
            val request = launch.copy(target = target)
            val invalidPlan = review.copy(request = request)
            val replies =
                listOf(
                    adapter.bind(target),
                    adapter.check(build),
                    adapter.destinations(target),
                    adapter.resolve(request),
                )
            for (reply in replies) assertConnectionFailure(reply, missing)

            val operations =
                listOf(
                    adapter.build(build),
                    adapter.launch(invalidPlan, request.grant),
                    adapter.browseDocs(DocumentationViewRequest(target)),
                )
            for (operation in operations) {
                val events = operation.events().use { it.toList() }
                assertConnectionFailure(checkNotNull(events.last().terminal), missing)
                assertEquals(OperationPhase.FAILED, events.last().phase)
                assertTrue(events.all { it.outputs.isEmpty() })
                assertTrue(events.none { it.stage == "process-started" })
            }
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun assertConnectionFailure(
        result: Result<*>,
        missing: Path,
    ) {
        val diagnostic = (result as Result.Failure).diagnostics.single()
        assertEquals("sdk.connection", diagnostic.code)
        assertTrue(diagnostic.message.contains(missing.toString()), diagnostic.message)
    }
}
