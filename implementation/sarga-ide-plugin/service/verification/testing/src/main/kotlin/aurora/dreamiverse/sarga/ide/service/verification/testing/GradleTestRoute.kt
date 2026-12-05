package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult

internal class GradleTestRoute(private val gradle: GradleAccess) {
    fun discover(target: TargetRef): Result<List<TestCaseRef>> = when (val paths = gradle.taskPaths(target)) {
        is Result.Failure -> paths
        is Result.Success -> Result.success(
            paths.value.filter { it == testTask(target) }.map { TestCaseRef(it, "Sarga Gradle", target, emptyList(), null, it) },
        )
    }

    fun run(request: TestRunRequest): Operation<TestRunResult> {
        val test = request.cases.singleOrNull()
        val path = test?.gradleTask
        if (test == null || path != testTask(test.target) || path != test.id || test.roles.isNotEmpty() || request.build != null) {
            return TestOperation.rejected(testFailure(
                "testing.gradle-selection", "Select one declared Gradle target test. It builds its own test inputs.",
            ))
        }

        val local = localDestination(test.target)
        val destination = request.destinations.singleOrNull() ?: local
        if (request.destinations.size > 1 || destination.id != local.id || destination.kind != local.kind ||
            destination.platform != local.platform || destination.architecture != local.architecture) {
            return TestOperation.rejected(testFailure("testing.gradle-destination", "The declared Gradle target test runs locally."))
        }

        val selection = request.copy(destinations = listOf(destination))
        val task = GradleTaskRequest(test.target, path, emptyList(), request.grant.copy(action = path))
        return when (val declared = discover(test.target)) {
            is Result.Failure -> TestOperation.rejected(declared)
            is Result.Success -> if (test !in declared.value) {
                TestOperation.rejected(testFailure("testing.gradle-stale", "Select a test from the current Gradle target."))
            } else {
                GradleTestOperation(gradle.invoke(task), selection, test, destination, path)
            }
        }
    }

    private fun testTask(target: TargetRef): String = "${target.module.trimEnd(':')}:sargaTest__${target.target}"

    private fun localDestination(target: TargetRef): RunDestination = RunDestination(
        "local", System.getProperty("os.name"), "local", "Gradle", System.getProperty("os.arch"),
        CapabilitySet(setOf("gradle-test"), emptyMap(), target.graphFingerprint),
    )
}
