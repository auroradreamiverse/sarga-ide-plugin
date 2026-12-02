package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Duration

class TestResultsTest {
    private val workspace = WorkspaceRef("game", URI("file:///game/"), 4)
    private val target = TargetRef(workspace, ":game", "client", "sarga", "graph", SourceDialect.KOTLIN)
    private val build = ArtefactRef(URI("file:///game/build/game.apk"), "apk", "build-fingerprint", target, "build-1", null)
    private val destination = RunDestination("android-emulator", "Android", "emulator", "api-level", "arm64", CapabilitySet(
        setOf("run"), emptyMap(), "device-revision",
    ))
    private val test = TestCaseRef("login.join-lobby", "smoke", target, listOf("client"), null)
    private val grant = ActionGrant(workspace, "testing.run", true, target.graphFingerprint, "approved")
    private val request = TestRunRequest(listOf(test), build, listOf(destination), grant)
    private val observation = TestCaseResult(
        test, RunRef("run-1", build, destination.id, "client", "device-process"), destination, "failed",
        Duration.ofMillis(825), emptyList(), emptyList(), build = build,
    )
    private val reports = TestResults()

    @Test
    fun `rejects results for the wrong device and retains the exact case when retrying`() {
        val result = TestRunResult("test-1", request, listOf(observation), emptyList())
        assertEquals(Result.Success(result), reports.reconcile(request, result))
        val mismatched = result.copy(cases = listOf(observation.copy(destination = destination.copy(id = "other-device"))))
        assertEquals("testing.result-mismatch", (reports.reconcile(request, mismatched) as Result.Failure).diagnostics.single().code)
        assertEquals(Result.Success(request), reports.retry(observation, grant))
    }

    @Test
    fun `does not accept an unrelated build as test evidence`() {
        val foreign = observation.copy(build = build.copy(identity = "other-build"))
        val result = TestRunResult("test-1", request, listOf(foreign), emptyList())
        assertEquals("testing.result-mismatch", (reports.reconcile(request, result) as Result.Failure).diagnostics.single().code)
    }
}
