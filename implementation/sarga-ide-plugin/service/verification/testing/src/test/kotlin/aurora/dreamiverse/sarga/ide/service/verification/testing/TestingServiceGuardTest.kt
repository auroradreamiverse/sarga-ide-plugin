package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RetainedTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkTestAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.net.URI

class TestingServiceGuardTest {
    private val workspace = WorkspaceRef("course", URI.create("file:///course"), 1)
    private val target = TargetRef(workspace, ":game", "client", "sarga", "graph", SourceDialect.KOTLIN)
    private val build = ArtefactRef(URI.create("file:///course/game.apk"), "apk", "build", target, "build-1", null)
    private val test = TestCaseRef("join-lobby", "smoke", target, listOf("client"), null)
    private val grant = ActionGrant(workspace, "testing.run", true, target.graphFingerprint, "selected")
    private val destination = RunDestination("android", "Android", "emulator", "test phone", "arm64", capabilities())
    private val request = TestRunRequest(listOf(test), build, listOf(destination), grant)

    @Test
    fun refusesApprovalForAnEarlierOrDifferentTestSelection() {
        val service = service()
        val denied =
            listOf(
                grant.copy(trusted = false),
                grant.copy(action = "testing.compare"),
                grant.copy(workspace = workspace.copy(revision = 2)),
                grant.copy(confirmation = ""),
                grant.copy(selectionFingerprint = " "),
                grant.copy(selectionFingerprint = "previous"),
            )
        for (invalid in denied) assertRejected(service.run(request.copy(grant = invalid)), "testing.unapproved")
        assertRejected(service.run(request.copy(cases = emptyList())), "testing.selection")
        assertRejected(service.run(request.copy(destinations = emptyList())), "testing.destination")
    }

    @Test
    fun rejectsAmbiguousCasesBuildsAndDestinationsBeforeDispatch() {
        val service = service()
        val differentTargets =
            listOf(
                target.copy(workspace = workspace.copy(revision = 2)),
                target.copy(graphFingerprint = "older"),
                target.copy(sdk = "another-sdk"),
                target.copy(dialect = SourceDialect.JAVA),
            )
        val invalids =
            listOf(
                request.copy(cases = listOf(test, test)),
                request.copy(cases = listOf(test.copy(id = ""))),
                request.copy(cases = listOf(test.copy(suite = ""))),
                request.copy(cases = listOf(test.copy(roles = listOf("")))),
                request.copy(cases = listOf(test.copy(roles = listOf("client", "client")))),
                request.copy(build = build.copy(target = target.copy(workspace = workspace.copy(revision = 2)))),
                request.copy(build = build.copy(target = null)),
                request.copy(destinations = listOf(destination, destination)),
                request.copy(destinations = listOf(destination.copy(id = ""))),
                request.copy(destinations = listOf(destination.copy(platform = ""))),
                request.copy(destinations = listOf(destination.copy(kind = ""))),
            ) +
                differentTargets.map { other ->
                    request.copy(cases = listOf(test, test.copy(id = "other", target = other)))
                }
        for (invalid in invalids) assertRejected(service.run(invalid), "testing.selection")
    }

    @Test
    fun preservesProviderErrorsAndRejectsMismatchedDiscoveredCases() {
        val path = ":game:sargaTest__client"
        val task = TestCaseRef(path, "Sarga Gradle", target, emptyList(), null, path)
        val unsupported = testFailure("sdk.unsupported", "The installed SDK has no typed test inventory.")
        val unpublished = testFailure("PROJECT_DECLARATIONS_REQUIRED", "Publish the authored SDK project declarations.")
        val gradleError = testFailure("gradle.unavailable", "The selected Gradle model is unavailable.")
        val nativeError = testFailure("TEST_TARGET_CHANGED", "The selected SDK target has changed.")
        for (independent in listOf(unsupported, unpublished)) {
            assertEquals(
                Result.Success(listOf(task)),
                service(independent, Result.Success(listOf(":game:assemble", path))).discover(target),
            )
            assertEquals(
                Result.Failure(independent.diagnostics + gradleError.diagnostics),
                service(independent, gradleError).discover(target),
            )
        }
        assertEquals(nativeError, service(nativeError).discover(target))
        assertEquals(Result.Success(listOf(test)), service(Result.Success(listOf(test)), gradleError).discover(target))
        assertEquals("testing.discovery", code(service(Result.Success(listOf(test.copy(id = "")))).discover(target)))
        assertEquals(
            "testing.discovery",
            code(service(Result.Success(listOf(test.copy(target = target.copy(target = "server"))))).discover(target)),
        )
        assertEquals(
            "testing.discovery",
            code(service(Result.Success(listOf(task)), Result.Success(listOf(path))).discover(target)),
        )
    }

    @Test
    fun keepsGradleSelectionsLocalAndChecksThatTheTaskStillExists() {
        val path = ":game:sargaTest__client"
        val task = TestCaseRef(path, "Sarga Gradle", target, emptyList(), null, path)
        val local =
            RunDestination(
                "local",
                System.getProperty("os.name"),
                "local",
                "Gradle",
                System.getProperty("os.arch"),
                capabilities(),
            )
        val selected = request.copy(cases = listOf(task), build = null, destinations = listOf(local))
        val invalidCases =
            listOf(
                selected.copy(cases = listOf(task, test)),
                selected.copy(cases = listOf(task.copy(gradleTask = ":game:assemble"))),
                selected.copy(cases = listOf(task.copy(id = "other-task"))),
                selected.copy(cases = listOf(task.copy(roles = listOf("client")))),
                selected.copy(build = build),
            )
        for (invalid in invalidCases) assertRejected(service().run(invalid), "testing.gradle-selection")
        val wrongDestinations =
            listOf(
                listOf(local, destination),
                listOf(local.copy(id = "other")),
                listOf(local.copy(kind = "simulator")),
                listOf(local.copy(platform = "Android")),
                listOf(local.copy(architecture = "other")),
            )
        for (destinations in wrongDestinations) {
            assertRejected(service().run(selected.copy(destinations = destinations)), "testing.gradle-destination")
        }
        assertRejected(service().run(selected), "testing.gradle-stale")
        val unavailable = testFailure("gradle.unavailable", "The selected Gradle model is unavailable.")
        assertRejected(
            service(tasks = unavailable).run(selected.copy(destinations = emptyList())),
            "gradle.unavailable",
        )
    }

    @Test
    fun validatesTheComparisonAndKeepsSdkErrorsAndMetadata() {
        val comparison = ResultComparison(build, build.copy(identity = "current"), "build")
        val unsupported = testFailure("sdk.unsupported", "No typed comparison for this receipt.")
        val missing = testFailure("RECEIPT_CHANGED", "The saved test receipt was changed.")
        val fallback = service(comparison = unsupported)
        assertEquals("testing.comparison", code(fallback.compare(comparison.copy(kind = ""))))
        assertEquals(
            "testing.comparison",
            code(fallback.compare(comparison.copy(before = build.copy(uri = URI("app.apk"))))),
        )
        assertEquals("testing.comparison", code(fallback.compare(comparison.copy(after = build.copy(identity = "")))))
        val response = fallback.compare(comparison) as Result.Success
        assertEquals("build → current", response.value.differences["content"])
        assertEquals(missing, service(comparison = missing).compare(comparison))
        val correct = ComparisonView(comparison.before, comparison.after, emptyMap(), emptyList())
        assertEquals(Result.Success(correct), service(comparison = Result.Success(correct)).compare(comparison))
        for (different in listOf(correct.copy(before = correct.after), correct.copy(after = correct.before))) {
            assertEquals(
                "testing.comparison",
                code(service(comparison = Result.Success(different)).compare(comparison)),
            )
        }
    }

    private fun assertRejected(
        operation: Operation<TestRunResult>,
        expected: String,
    ) {
        val event = operation.events().use { it.toList().single() }
        assertEquals(operation.id, event.operationId)
        assertEquals(expected, code(checkNotNull(event.terminal)))
        assertEquals(Result.Success(Unit), operation.cancel())
    }

    private fun code(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun capabilities() = CapabilitySet(setOf("run"), emptyMap(), "selected")

    private fun service(
        cases: Result<List<TestCaseRef>> = Result.Success(emptyList()),
        tasks: Result<List<String>> = Result.Success(emptyList()),
        comparison: Result<ComparisonView>? = null,
    ): TestingService {
        val provider = BoundaryReplies(cases, tasks, comparison)
        return TestingService(provider, provider)
    }

    // Missing and inconsistent boundary replies cannot be requested from the real SDK or Gradle model.
    private class BoundaryReplies(
        private val cases: Result<List<TestCaseRef>>,
        private val tasks: Result<List<String>>,
        private val comparison: Result<ComparisonView>?,
    ) : SdkTestAccess,
        GradleAccess {
        override fun discover(target: TargetRef) = cases

        override fun discoverBuild(selection: TestBuildSelection) = cases

        override fun retainedTests(matrix: ArtefactRef): Result<List<TestCaseResult>> =
            error("No retained matrix was requested.")

        override fun retainedTestCell(
            matrix: ArtefactRef,
            cellId: String,
        ): Result<RetainedTestCell> = error("No retained cell was requested.")

        override fun compare(request: ResultComparison) = checkNotNull(comparison)

        override fun run(request: TestRunRequest): Operation<TestRunResult> = error("Rejected before native run.")

        override fun retry(
            request: TestRunRequest,
            previous: TestCaseResult,
        ): Operation<TestRunResult> = error("Rejected before native retry.")

        override fun taskPaths(target: TargetRef) = tasks

        override fun dialect(root: URI): Result<SourceDialect> = error("No Gradle import was requested.")

        override fun close(workspace: WorkspaceRef) = Unit

        override fun readModel(
            workspace: WorkspaceRef,
            grant: ActionGrant,
        ): Operation<GradleBuildModel> = error("No Gradle import was requested.")

        override fun validateTask(request: GradleTaskRequest): Result<Unit> = error("Rejected before validation.")

        override fun invoke(request: GradleTaskRequest): Operation<BuildOutput> =
            error("Rejected before Gradle execution.")
    }
}
