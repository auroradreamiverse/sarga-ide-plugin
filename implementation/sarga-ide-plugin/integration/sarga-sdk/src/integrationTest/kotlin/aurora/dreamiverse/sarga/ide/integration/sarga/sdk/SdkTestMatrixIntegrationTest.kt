package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
class SdkTestMatrixIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun reportsRealUnitConversionAssertionsAndRetriesTheFailedCellInAFreshSdkSession() {
        val fixture = InstalledSdkProject(root)
        val initial = fixture.initialize()
        val project = fixture.root
        installDistanceAssertions(project)
        val target =
            initial.copy(
                target = "smoke",
                graphFingerprint = sdkFixtureDigest(project.resolve("sarga.project.json")),
            )
        SargaSdkAdapter().use { adapter ->
            val providers = courseValue(adapter.bind(target))
            val tests = providers.testing
            val approval = ActionGrant(target.workspace, "compile", true, target.graphFingerprint, "approved")
            val build = BuildRequest(target, "jvm", "main", "macos", "aarch64", "local-jvm", "compile", approval)
            val compiled = checkNotNull(courseValue(courseTerminal(adapter.build(build))).primary)
            val cases = courseValue(tests.discover(target))
            assertEquals(setOf("correct-distance", "incorrect-distance"), cases.map { it.id }.toSet())
            val destination =
                courseValue(adapter.destinationOptions(RunDestinationQuery(target))).single { it.id == "local-desktop" }
            val grant = approval.copy(action = "testing.run")
            val request = TestRunRequest(cases, compiled, listOf(destination), grant, "local-jvm", listOf("main"))

            val declined =
                courseTerminal(
                    tests.run(request.copy(grant = grant.copy(trusted = false))),
                ) as Result.Failure
            assertEquals("testing.review", declined.diagnostics.single().code)
            val results = matrix(tests.run(request))
            assertEquals(request, results.request)
            val correct = results.cases.single { it.test.id == "correct-distance" }
            val incorrect = results.cases.single { it.test.id == "incorrect-distance" }
            val passed = checkNotNull(correct.native).assertions.single()
            val failed = checkNotNull(incorrect.native).assertions.single()
            assertEquals("passed", correct.status)
            assertEquals("failed", incorrect.status)
            assertTrue(passed.passed)
            assertFalse(failed.passed)
            assertTrue(checkNotNull(failed.message).contains("actual 2.5 m"))
            assertTrue(results.cases.all { it.evidence.isNotEmpty() })
            assertEquals(destination, incorrect.destination)
            assertEquals(compiled, incorrect.build)

            adapter.close(target.workspace)
            retryInFreshSession(request, incorrect)
        }
    }

    private fun retryInFreshSession(
        request: TestRunRequest,
        incorrect: TestCaseResult,
    ) {
        val native = checkNotNull(incorrect.native)
        val archived = checkNotNull(native.matrixReceipt)
        assertEquals("sarga-test-matrix", archived.format)
        assertEquals(native.matrixId, archived.nativeOperationId)

        SargaSdkAdapter().use { fresh ->
            val reopened = courseValue(fresh.bind(incorrect.test.target))
            val retryRequest = request.copy(cases = listOf(incorrect.test))
            val missingRef = native.copy(matrixReceipt = archived.copy(receiptId = "missing-matrix"))
            val missing =
                courseTerminal(
                    reopened.testing.retry(retryRequest, incorrect.copy(native = missingRef)),
                ) as Result.Failure
            assertEquals("TEST_MATRIX_UNAVAILABLE", missing.diagnostics.single().code)

            val changed = courseTerminal(reopened.testing.retry(request, incorrect)) as Result.Failure
            assertEquals("TEST_RETRY_SELECTION_CHANGED", changed.diagnostics.single().code)
            val retry = matrix(reopened.testing.retry(retryRequest, incorrect)).cases.single()
            assertEquals("failed", retry.status)
            assertEquals(incorrect.test, retry.test)
            assertEquals(native.cellId, retry.native?.cellId)
            assertEquals(native.matrixId, retry.native?.retryOf)
            val retainedRetry = checkNotNull(retry.native?.matrixReceipt)
            val evidence = courseValue(reopened.artefacts.open(retainedRetry))
            assertTrue(archived.receiptId in evidence.dependencyReceiptIds)
        }
    }

    private fun matrix(operation: Operation<TestRunResult>): TestRunResult {
        val events = operation.events().use { it.toList() }
        return when (val terminal = checkNotNull(events.last().terminal)) {
            is Result.Success -> {
                terminal.value
            }

            is Result.Failure -> {
                events.mapNotNull { it.snapshot }.lastOrNull()
                    ?: error(terminal.diagnostics.joinToString { it.message })
            }
        }
    }

    private fun installDistanceAssertions(project: Path) {
        val sources =
            listOf(
                "sarga.project.json",
                "sarga.run.json",
                "src/main/sarga/example/Main.sarga",
                "src/test/sarga/example/Smoke.sarga",
            )
        for (source in sources) {
            val destination = project.resolve(source)
            Files.createDirectories(destination.parent)
            checkNotNull(javaClass.getResourceAsStream("/sdk-distance-assertions/$source")).use { contents ->
                Files.copy(contents, destination, REPLACE_EXISTING)
            }
        }
    }
}
