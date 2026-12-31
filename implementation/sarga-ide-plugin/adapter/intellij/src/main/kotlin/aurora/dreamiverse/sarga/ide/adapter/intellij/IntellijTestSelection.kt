package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef

/** Selects a declared project test or an exact SDK cell for one saved build. */
internal class IntellijTestSelection(
    private val requests: IntellijRequests,
) {
    suspend fun select(
        target: TargetRef,
        showEmpty: suspend () -> Unit = {},
    ): IntellijReviewedTest? {
        val sources =
            listOf("Project tests" to null) +
                testBuilds(target).map { build ->
                    (build.format + " · " + build.uri) to build
                }
        val selection = requests.choose("Sarga Test Discovery Source", sources) { it.first } ?: return null
        val build = selection.second
        val tests = catalogue(target, build)
        if (tests.isEmpty()) showEmpty()
        return requests.choose("Sarga Test Case", tests) { "${it.suite} · ${it.id}" }?.let { selected ->
            prepare(selected, build)
        }
    }

    suspend fun prepare(
        test: TestCaseRef,
        build: ArtefactRef?,
    ): IntellijReviewedTest? =
        if (test.gradleTask != null && build == null) IntellijReviewedTest(test) else selectNative(test, build)

    suspend fun catalogue(
        target: TargetRef,
        build: ArtefactRef?,
    ): List<TestCaseRef> {
        val tests =
            if (build == null) {
                requests.query<List<TestCaseRef>>(target, SargaWorkflowServer::tests)
            } else {
                testsForBuild(target, build)
            }
        return tests.filter { it.target == target }
    }

    private suspend fun selectNative(
        test: TestCaseRef,
        retained: ArtefactRef?,
    ): IntellijReviewedTest? {
        val build = retained ?: selectBuild(test) ?: return null
        val bound =
            if (retained != null) {
                test
            } else {
                testsForBuild(test.target, build).singleOrNull { it.id == test.id && it.suite == test.suite }
            }
        val native = checkNotNull(bound?.native) { "The selected build does not declare this test case." }
        val available = native.cellChoices.filter { it.availability == "supported" && it.prerequisites.isEmpty() }
        check(available.isNotEmpty()) {
            native.cellChoices.firstNotNullOfOrNull { it.prerequisites.firstOrNull()?.message }
                ?: "Sarga reported no qualified cell for this test and build."
        }
        return requests
            .choose("Review Sarga Test Cell", available) {
                "${it.toolchainId} · ${it.evidenceMode} · ${it.roleIds.joinToString()} · " +
                    "${it.destinationId} · ${it.abi}"
            }?.let { choice ->
                IntellijReviewedTest(
                    bound,
                    build,
                    listOf(native.destinations.single { it.id == choice.destinationId }),
                    choice,
                )
            }
    }

    private suspend fun testsForBuild(
        target: TargetRef,
        build: ArtefactRef,
    ): List<TestCaseRef> = requests.query(TestBuildSelection(target, build), SargaWorkflowServer::testsForBuild)

    private suspend fun testBuilds(
        target: TargetRef,
        eligible: List<String> = emptyList(),
    ): List<ArtefactRef> =
        readSavedArtefacts(requests, target)
            .filter { it.isAvailable() && it.ref.receiptId != null }
            .map { it.ref }
            .filter { ref ->
                if (eligible.isNotEmpty()) {
                    ref.receiptId in eligible
                } else {
                    ref.format == "jvm-class-archive" || ref.uri.path?.endsWith(".json") == true
                }
            }

    private suspend fun selectBuild(test: TestCaseRef): ArtefactRef? {
        val builds = testBuilds(test.target, test.native?.eligibleBuildIds.orEmpty())
        check(builds.isNotEmpty()) { "Sarga reported no current build receipt eligible for this test." }
        return requests.choose("Sarga Test Build", builds) { "${it.receiptId} · ${it.identity}" }
    }
}

internal data class IntellijReviewedTest(
    val test: TestCaseRef,
    val build: ArtefactRef? = null,
    val destinations: List<RunDestination> = emptyList(),
    val choice: NativeTestChoice? = null,
)
