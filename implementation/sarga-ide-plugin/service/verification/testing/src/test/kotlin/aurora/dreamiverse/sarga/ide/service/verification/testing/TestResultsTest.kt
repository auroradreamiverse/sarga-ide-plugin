package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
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
import org.junit.jupiter.api.Assertions.assertInstanceOf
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

    @Test
    fun verifiesExactCasesAndAttributableExecutionEvidence() {
        val run = checkNotNull(observation.run)
        val log = build.copy(uri = URI("file:///game/build/device-log.txt"), format = "log", producer = "test-1")
        val otherBuild = build.copy(target = target.copy(workspace = workspace.copy(revision = 5)))
        val result = TestRunResult("test-1", request, listOf(observation.copy(evidence = listOf(log))), emptyList())
        assertEquals(Result.Success(result), reports.reconcile(request, result))
        val invalids =
            listOf(
                observation.copy(test = test.copy(id = "different-case")),
                observation.copy(status = "success"),
                observation.copy(duration = Duration.ofMillis(-1)),
                observation.copy(build = otherBuild),
                observation.copy(build = build.copy(format = "")),
                observation.copy(evidence = listOf(log.copy(target = otherBuild.target))),
                observation.copy(evidence = listOf(log.copy(uri = URI("relative-log.txt")))),
                observation.copy(run = run.copy(id = "")),
                observation.copy(run = run.copy(destinationId = "other-device")),
                observation.copy(run = run.copy(role = "")),
                observation.copy(run = run.copy(role = "server")),
                observation.copy(run = run.copy(build = run.build.copy(identity = "earlier-build"))),
                observation.copy(run = null, build = null),
            )
        for (invalid in invalids) {
            assertMismatch(result.copy(cases = listOf(invalid)))
        }
        assertMismatch(result.copy(id = ""))
        assertMismatch(result.copy(cases = listOf(observation, observation)))
        assertMismatch(result.copy(request = request.copy(mode = "different")))

        val skipped = result.copy(cases = listOf(observation.copy(run = null, build = null, status = "skipped")))
        assertEquals(Result.Success(skipped), reports.reconcile(request, skipped))
        val noPin = request.copy(build = null)
        assertEquals(
            Result.Success(result.copy(request = noPin)),
            reports.reconcile(noPin, result.copy(request = noPin)),
        )
    }

    @Test
    fun retriesOnlyTheOriginalFailedCellWithItsBuildRoleAndEvidenceMode() {
        val native =
            NativeTestCell(
                "matrix",
                "client-phone",
                "catalogue-v2",
                "client",
                "instrumented",
                null,
                emptyList(),
                emptyList(),
            )
        val observed = observation.copy(native = native)
        val pinned = request.copy(roleIds = listOf("client"), mode = native.mode)
        val result = TestRunResult("test-1", pinned, listOf(observed), emptyList())
        assertEquals(Result.Success(result), reports.reconcile(pinned, result))
        assertEquals(Result.Success(pinned), reports.retry(observed, grant))
        val unpinned = pinned.copy(roleIds = emptyList())
        val unpinnedResult = result.copy(request = unpinned)
        assertEquals(Result.Success(unpinnedResult), reports.reconcile(unpinned, unpinnedResult))

        val invalidRole = result.copy(cases = listOf(observed.copy(native = native.copy(roleId = "server"))))
        assertEquals("testing.result-mismatch", code(reports.reconcile(pinned, invalidRole)))
        val changedRoles = pinned.copy(roleIds = listOf("server"))
        assertEquals(
            "testing.result-mismatch",
            code(reports.reconcile(changedRoles, result.copy(request = changedRoles))),
        )
        val blocked =
            listOf(
                observed.copy(status = "passed"),
                observed.copy(destination = destination.copy(id = "")),
                observed.copy(test = test.copy(id = "")),
            )
        for (row in blocked) assertEquals("testing.retry", code(reports.retry(row, grant)))
        assertEquals(
            "testing.retry-build",
            code(reports.retry(observed.copy(build = build.copy(target = null)), grant)),
        )
        val otherWorkspace = target.copy(workspace = workspace.copy(revision = 5))
        assertEquals(
            "testing.retry-build",
            code(reports.retry(observed.copy(build = build.copy(target = otherWorkspace)), grant)),
        )
    }

    @Test
    fun comparesRecordedBuildReceiptsAndReportsUnavailableFields() {
        val candidate =
            build.copy(
                uri = URI("file:///game/build/candidate.apk"),
                identity = "candidate",
                producer = null,
            )
        assertEquals("testing.comparison", code(reports.compare(ResultComparison(build, candidate, "unknown"))))
        assertEquals(
            "testing.comparison",
            code(reports.compare(ResultComparison(build.copy(identity = ""), candidate, "build"))),
        )
        assertEquals(
            "testing.comparison",
            code(reports.compare(ResultComparison(build, candidate.copy(format = ""), "build"))),
        )
        val result = reports.compare(ResultComparison(build, candidate, "build")) as Result.Success
        assertEquals(setOf("uri", "content", "producer"), result.value.differences.keys)
        assertEquals("build-1 → unreported", result.value.differences["producer"])
        val reversed = reports.compare(ResultComparison(candidate, build, "build")) as Result.Success
        assertEquals("unreported → build-1", reversed.value.differences["producer"])
        assertEquals(
            "testing.receipt-comparison",
            reversed.value.diagnostics
                .single()
                .code,
        )
    }

    private fun assertMismatch(result: TestRunResult) {
        assertEquals("testing.result-mismatch", code(reports.reconcile(request, result)))
    }

    private fun code(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
