package aurora.dreamiverse.sarga.ide.client.verification

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SdkProviders
import aurora.dreamiverse.sarga.ide.service.verification.testing.TestingService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_DISTANCE_TEST_PROJECT", matches = ".+")
class NativeVerificationClientIntegrationTest {
    @Test
    fun keepsTheOriginalFailedCellAndComparesItsNewReceipt() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            GradleAdapter().use { gradle ->
                val providers = success(sdk.bind(target))
                val client = VerificationClient(TestingService(providers.testing, gradle))
                val request = request(client, providers, target)
                val initial = failedMatrix(client.run(request))
                assertEquals(request, initial.request)
                assertEquals("passed", initial.cases.single { it.test.id == "correct-distance" }.status)
                val failed = initial.cases.single { it.test.id == "incorrect-distance" }
                assertEquals("failed", failed.status)
                assertEquals(request.build, failed.build)
                assertEquals(request.destinations.single(), failed.destination)
                val native = checkNotNull(failed.native)
                assertEquals("main", native.roleId)
                assertEquals("local-jvm", native.mode)
                assertFalse(native.assertions.single().passed)
                assertTrue(native.logs.any { Files.readString(Path.of(it)).contains("actual 2.5 m, expected 25.0 m") })

                val retried = failedMatrix(client.rerun(failed, request.grant)).cases.single()
                assertEquals(failed.test, retried.test)
                assertEquals(failed.build, retried.build)
                assertEquals(failed.destination, retried.destination)
                assertEquals(native.roleId, retried.native?.roleId)
                assertEquals(native.cellId, retried.native?.cellId)
                assertEquals(native.matrixId, retried.native?.retryOf)
                val before = failed.evidence.single()
                val after = retried.evidence.single()
                assertNotEquals(before.receiptId, after.receiptId)
                val compared = success(client.compare(ResultComparison(before, after, "test")))
                assertEquals(before, compared.before)
                assertEquals(after, compared.after)
                assertTrue("test-cell-elapsed" in compared.differences)
            }
        }
    }

    private fun request(
        client: VerificationClient,
        providers: SdkProviders,
        target: TargetRef,
    ): TestRunRequest {
        val cases = success(client.discover(target)).filter { it.suite == "units" && it.native != null }
        assertEquals(setOf("correct-distance", "incorrect-distance"), cases.map { it.id }.toSet())
        val build = build(providers, target)
        val destination =
            success(providers.run.destinationOptions(RunDestinationQuery(target)))
                .single { it.id == "local-desktop" }
        val grant =
            ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "reviewed distance cases")
        return TestRunRequest(cases, build, listOf(destination), grant, "local-jvm", listOf("main"))
    }

    private fun build(
        providers: SdkProviders,
        target: TargetRef,
    ): ArtefactRef {
        val action = success(providers.build.actions(target)).single { it.id == "compile" }
        val grant =
            ActionGrant(target.workspace, action.id, true, action.selectionFingerprint, "compile distance cases")
        val request =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                grant,
                action,
            )
        val output =
            providers.build
                .build(request)
                .events()
                .use { success(checkNotNull(it.toList().last().terminal)) }
        return (listOfNotNull(output.primary) + output.produced).distinct().single { it.format == "jvm-class-archive" }
    }

    private fun failedMatrix(operation: Operation<TestRunResult>): TestRunResult {
        val events = operation.events().use { it.toList() }
        assertEquals(OperationPhase.FAILED, events.last().phase)
        return checkNotNull(events.lastOrNull { it.snapshot != null }?.snapshot)
    }

    private fun target(): TargetRef {
        val root = Path.of(checkNotNull(System.getenv("SARGA_DISTANCE_TEST_PROJECT"))).toRealPath()
        val workspace = WorkspaceRef("distance-assertions", root.toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(workspace, ":", "smoke", sdk, "reviewed", SourceDialect.KOTLIN)
    }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }
}
