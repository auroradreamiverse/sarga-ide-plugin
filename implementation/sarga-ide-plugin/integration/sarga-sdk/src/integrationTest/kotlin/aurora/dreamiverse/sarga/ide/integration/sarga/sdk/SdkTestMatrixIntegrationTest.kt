package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkTestAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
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
    @Timeout(UNREAL_AUTOMATION_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_AUTOMATION_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_AUTOMATION_BUILD", matches = ".+")
    fun runsTheReviewedUnrealEditorCellAndRetainsItsNativeLogs() {
        val project = Path.of(System.getenv("SARGA_UNREAL_AUTOMATION_PROJECT")).toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("course-editor-tests", project.toUri(), 1),
                ":",
                "course",
                System.getenv("SARGA_SDK_EXECUTABLE"),
                "reviewed-editor-test",
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { adapter ->
            val providers = courseValue(adapter.bind(target))
            val builds =
                courseValue(providers.artefacts.browse(ArtefactQuery(target, "sarga.artifact.uri", null, null)))
            val build = builds.items.single { it.ref.receiptId == System.getenv("SARGA_UNREAL_AUTOMATION_BUILD") }.ref
            val tests = providers.testing
            val test =
                courseValue(tests.discoverBuild(TestBuildSelection(target, build))).single {
                    it.suite == "unreal.automation" &&
                        it.id == "Audio.Metasound.AutoFormat.ComputeNodeOutputFormat.AutoEmptyContainerReturnsDefault"
                }
            val native = checkNotNull(test.native)
            val choice = native.cellChoices.single()
            val destination = native.destinations.single()
            assertEquals("unreal-editor", choice.toolchainId)
            assertEquals("desktop-editor-play", destination.id)
            assertEquals(build.identity, choice.build.digest)
            val grant =
                ActionGrant(
                    target.workspace,
                    "testing.run",
                    true,
                    target.graphFingerprint,
                    "reviewed MetaSound automation cell",
                )
            val request =
                TestRunRequest(
                    listOf(test),
                    build,
                    listOf(destination),
                    grant,
                    choice.evidenceMode,
                    choice.roleIds,
                    listOf(choice.choiceId),
                )
            val cell = courseValue(courseTerminal(tests.run(request))).cases.single()
            assertEquals("passed", cell.status)
            val evidence = checkNotNull(cell.native)
            assertEquals(choice, evidence.choice)
            assertTrue(evidence.logs.any { Files.isRegularFile(Path.of(it)) })
            assertEquals("sarga-test-matrix", checkNotNull(evidence.matrixReceipt).format)
        }
    }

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
            val cases = courseValue(tests.discoverBuild(TestBuildSelection(target, compiled)))
            assertEquals(setOf("correct-distance", "incorrect-distance"), cases.map { it.id }.toSet())
            val destination =
                cases
                    .first()
                    .native
                    ?.destinations
                    ?.single { it.id == "local-desktop" }
                    ?: error("The SDK did not return the saved build's test destination.")
            val choices =
                cases.map { test ->
                    checkNotNull(test.native).cellChoices.single {
                        it.evidenceMode ==
                            "local-jvm"
                    }
                }
            val grant = approval.copy(action = "testing.run")
            val request =
                TestRunRequest(
                    cases,
                    compiled,
                    listOf(destination),
                    grant,
                    "local-jvm",
                    listOf("main"),
                    choices.map { it.choiceId },
                )

            val declined =
                courseTerminal(
                    tests.run(request.copy(grant = grant.copy(trusted = false))),
                ) as Result.Failure
            assertEquals("testing.review", declined.diagnostics.single().code)
            rejectsUnreviewedMatrixSelections(tests, request, destination)
            val results = matrix(tests.run(request))
            val incorrect = assertDistanceEvidence(request, results)
            val correct = results.cases.single { it.test.id == "correct-distance" }
            verifyDifferentCasesCannotProduceAPerformanceDelta(tests, correct, incorrect)
            val passedMatrix = runPassingCell(tests, request, correct)

            adapter.close(target.workspace)
            retryInFreshSession(request, incorrect, passedMatrix)
        }
    }

    private fun rejectsUnreviewedMatrixSelections(
        tests: SdkTestAccess,
        request: TestRunRequest,
        destination: RunDestination,
    ) {
        val first = request.cases.first()
        val native = checkNotNull(first.native)
        val stale = first.copy(native = native.copy(catalogueRevision = "prior-${native.catalogueRevision}"))
        val invalid =
            mapOf(
                "duplicate case" to request.copy(cases = listOf(first, first)),
                "duplicate destination" to request.copy(destinations = listOf(destination, destination)),
                "duplicate role" to request.copy(roleIds = listOf("main", "main")),
                "duplicate choice" to request.copy(choiceIds = List(2) { request.choiceIds.first() }),
                "unlisted mode" to request.copy(mode = "unavailable-device"),
                "unlisted role" to request.copy(roleIds = listOf("server")),
                "unlisted destination" to request.copy(destinations = listOf(destination.copy(id = "other-desktop"))),
                "different ABI" to request.copy(destinations = listOf(destination.copy(architecture = "x64"))),
                "retired catalogue" to request.copy(cases = listOf(stale, request.cases.last())),
                "forged choice" to request.copy(choiceIds = listOf("different-cell")),
                "incomplete choice" to request.copy(choiceIds = request.choiceIds.take(1)),
            )
        for ((reason, selection) in invalid) {
            val failure = courseTerminal(tests.run(selection)) as Result.Failure
            assertEquals("testing.selection", failure.diagnostics.single().code, reason)
        }
    }

    private fun assertDistanceEvidence(
        request: TestRunRequest,
        results: TestRunResult,
    ): TestCaseResult {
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
        assertEquals(request.destinations.single(), incorrect.destination)
        assertEquals(request.build, incorrect.build)
        return incorrect
    }

    private fun verifyDifferentCasesCannotProduceAPerformanceDelta(
        tests: SdkTestAccess,
        passed: TestCaseResult,
        failed: TestCaseResult,
    ) {
        val baseline = passed.evidence.single()
        val candidate = failed.evidence.single()
        val comparison = courseValue(tests.compare(ResultComparison(baseline, candidate, "test")))
        assertEquals(baseline, comparison.before)
        assertEquals(candidate, comparison.after)
        val metric = comparison.differences.getValue("test-cell-elapsed")
        val duration = Regex("[0-9]+ ms → [0-9]+ ms")
        assertTrue(duration.matches(metric), metric)
        assertEquals("main → main", comparison.differences["measurement.roleId"])
        val build = checkNotNull(failed.build)
        assertEquals("${build.identity} → ${build.identity}", comparison.differences["measurement.inputDigest"])
        val unavailable = comparison.diagnostics.single()
        assertEquals("testing.metric-unavailable", unavailable.code)
        assertTrue("settings" in unavailable.message, unavailable.message)

        val mixedReceipts = courseValue(tests.compare(ResultComparison(build, candidate, "test")))
        val elapsed = mixedReceipts.differences.getValue("test-cell-elapsed")
        assertTrue(elapsed.startsWith("unreported → "), elapsed)
        assertTrue("metricUnavailable" in mixedReceipts.diagnostics.single().message)
    }

    private fun runPassingCell(
        tests: SdkTestAccess,
        request: TestRunRequest,
        correct: TestCaseResult,
    ): ArtefactRef {
        val correctChoice = checkNotNull(correct.native?.choice)
        val onlyPassing = request.copy(cases = listOf(correct.test), choiceIds = listOf(correctChoice.choiceId))
        val passed = matrix(tests.run(onlyPassing)).cases.single()
        assertEquals("passed", passed.status)
        return checkNotNull(passed.native?.matrixReceipt)
    }

    private fun retryInFreshSession(
        request: TestRunRequest,
        incorrect: TestCaseResult,
        passedMatrix: ArtefactRef,
    ) {
        val native = checkNotNull(incorrect.native)
        val archived = checkNotNull(native.matrixReceipt)
        assertEquals("sarga-test-matrix", archived.format)
        assertEquals(native.matrixId, archived.nativeOperationId)

        SargaSdkAdapter().use { fresh ->
            val reopened = courseValue(fresh.bind(incorrect.test.target))
            assertTrue(courseValue(reopened.testing.retainedTests(passedMatrix)).isEmpty())
            val saved = courseValue(reopened.testing.retainedTests(archived)).single()
            assertEquals(incorrect.test, saved.test)
            assertEquals(native.cellId, saved.native?.cellId)
            assertEquals(native.assertions, saved.native?.assertions)
            val retryRequest =
                request.copy(
                    cases = listOf(saved.test),
                    choiceIds = listOf(checkNotNull(saved.native?.choice).choiceId),
                )
            val missingRef = native.copy(matrixReceipt = archived.copy(receiptId = "missing-matrix"))
            val missing =
                courseTerminal(
                    reopened.testing.retry(retryRequest, incorrect.copy(native = missingRef)),
                ) as Result.Failure
            assertEquals("TEST_MATRIX_UNAVAILABLE", missing.diagnostics.single().code)

            val changed = courseTerminal(reopened.testing.retry(request, incorrect)) as Result.Failure
            assertEquals("TEST_RETRY_SELECTION_CHANGED", changed.diagnostics.single().code)
            val retainedRequest =
                retryRequest.copy(
                    build = checkNotNull(saved.build),
                    destinations = listOf(saved.destination),
                )
            val retry = matrix(reopened.testing.retry(retainedRequest, saved)).cases.single()
            assertEquals("failed", retry.status)
            assertEquals(saved.build, retry.build)
            assertEquals(saved.destination, retry.destination)
            assertEquals(incorrect.test, retry.test)
            assertEquals(native.cellId, retry.native?.cellId)
            assertEquals(native.matrixId, retry.native?.retryOf)
            val retainedRetry = checkNotNull(retry.native?.matrixReceipt)
            val evidence = courseValue(reopened.artefacts.open(retainedRetry))
            assertTrue(archived.receiptId in evidence.dependencyReceiptIds)

            val before = incorrect.evidence.single()
            val after = retry.evidence.single()
            assertNotEquals(before.receiptId, after.receiptId)
            val compared = courseValue(reopened.testing.compare(ResultComparison(before, after, "test")))
            assertEquals(before, compared.before)
            assertEquals(after, compared.after)
            assertTrue("test-cell-elapsed" in compared.differences)
            verifyRetainedBuildChange(reopened.testing, checkNotNull(saved.build), retainedRetry, retry)
        }
    }

    private fun verifyRetainedBuildChange(
        tests: SdkTestAccess,
        build: ArtefactRef,
        retained: ArtefactRef,
        retry: TestCaseResult,
    ) {
        val archive = Path.of(build.uri)
        val parked = archive.resolveSibling("parked-${archive.fileName}")
        val retainedPath = Path.of(retained.uri).resolve("matrix.json")
        val retainedDigest = sdkFixtureDigest(retainedPath)
        Files.move(archive, parked)
        try {
            val result = tests.retainedTests(retained) as Result.Failure
            assertEquals("TEST_RETRY_SELECTION_CHANGED", result.diagnostics.single().code)
            assertEquals(retainedDigest, sdkFixtureDigest(retainedPath))
        } finally {
            Files.move(parked, archive)
        }
        val restored = courseValue(tests.retainedTests(retained)).single()
        assertEquals(retry.native?.cellId, restored.native?.cellId)
        val live = retry.evidence.single()
        val saved = restored.evidence.single()
        assertEquals(saved.nativeOperationId, saved.producer)
        assertEquals(live.copy(producer = saved.nativeOperationId), saved)
        assertEquals("failed", restored.status)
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

private const val UNREAL_AUTOMATION_TIMEOUT_SECONDS = 600L
