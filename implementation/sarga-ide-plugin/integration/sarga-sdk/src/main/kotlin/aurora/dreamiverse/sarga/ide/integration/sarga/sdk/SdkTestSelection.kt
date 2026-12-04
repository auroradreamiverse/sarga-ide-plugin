package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoiceBuild
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest

/** Reconciles the editor's approved case identities with the build-bound SDK catalogue. */
internal fun reviewedTests(
    request: TestRunRequest,
    build: ArtefactRef,
    current: List<TestCaseRef>,
): ReviewedTestMatrix? {
    val selected =
        request.cases.mapNotNull { test ->
            current.singleOrNull { it.target == test.target && it.suite == test.suite && it.id == test.id }
        }
    if (!distinctSelection(request) || selected.size != request.cases.size) return null
    val revision = selected.mapNotNull { it.native?.catalogueRevision }.distinct().singleOrNull()
    val roles = request.roleIds.ifEmpty { selected.flatMap { it.roles }.distinct() }
    val mode = request.mode ?: selectedModes(selected).singleOrNull()
    return if (revision != null && mode != null && admits(request, build, selected, roles, mode)) {
        offeredChoices(request, build, selected, roles, mode, revision)?.let {
            ReviewedTestMatrix(build, revision, roles, mode, it)
        }
    } else {
        null
    }
}

private fun offeredChoices(
    request: TestRunRequest,
    build: ArtefactRef,
    cases: List<TestCaseRef>,
    roles: List<String>,
    mode: String,
    revision: String,
): List<NativeTestChoice>? {
    val advertised = cases.flatMap { it.native?.cellChoices.orEmpty() }
    val explicit = request.choiceIds.toSet()
    return when {
        explicit.isNotEmpty() && request.cases.any { it.native?.catalogueRevision != revision } -> {
            null
        }

        advertised.isEmpty() -> {
            emptyList<NativeTestChoice>().takeIf { explicit.isEmpty() }
        }

        else -> {
            matchChoices(
                request,
                cases,
                advertised,
                NativeTestChoiceBuild(build.format, build.receiptId, build.identity),
                roles,
                mode,
            )
        }
    }
}

private fun matchChoices(
    request: TestRunRequest,
    cases: List<TestCaseRef>,
    advertised: List<NativeTestChoice>,
    pin: NativeTestChoiceBuild,
    roles: List<String>,
    mode: String,
): List<NativeTestChoice>? {
    val explicit = request.choiceIds.toSet()
    val selected = request.destinations.associateBy { it.id }
    val matching =
        advertised.filter { choice ->
            choice.evidenceMode == mode && choice.roleIds == roles && choice.build == pin &&
                choice.availability == "supported" && choice.prerequisites.isEmpty() &&
                (explicit.isEmpty() || choice.choiceId in explicit) &&
                selected[choice.destinationId]?.let { destination ->
                    explicit.isEmpty() || listOf(destination.platform, destination.architecture, destination.kind) ==
                        listOf(choice.platform, choice.abi, choice.destinationKind)
                } == true
        }
    val expected = cases.flatMap { test -> selected.keys.map { Triple(test.suite, test.id, it) } }.toSet()
    val actual = matching.associate { Triple(it.suiteId, it.caseId, it.destinationId) to it.choiceId }
    val toolchain = matching.map { it.toolchainId to it.toolchainRevision }.distinct().singleOrNull()
    val identities = actual.values.toSet()
    return matching.takeIf {
        expected == actual.keys && identities.size == matching.size && toolchain != null &&
            (explicit.isEmpty() || identities == explicit)
    }
}

private fun admits(
    request: TestRunRequest,
    build: ArtefactRef,
    cases: List<TestCaseRef>,
    roles: List<String>,
    mode: String,
): Boolean =
    roles.isNotEmpty() &&
        cases.all { test ->
            val declaration = test.native
            declaration != null &&
                mode in declaration.modes &&
                build.receiptId in declaration.eligibleBuildIds &&
                test.roles.containsAll(roles) &&
                request.destinations.all { it.id in declaration.destinationIds }
        }

private fun selectedModes(cases: List<TestCaseRef>): Set<String> =
    cases
        .map {
            it.native
                ?.modes
                .orEmpty()
                .toSet()
        }.reduce(Set<String>::intersect)

private fun distinctSelection(request: TestRunRequest): Boolean =
    request.cases.isNotEmpty() && request.cases
        .map { it.id }
        .distinct()
        .size == request.cases.size &&
        request.destinations.isNotEmpty() &&
        request.destinations
            .map { it.id }
            .distinct()
            .size == request.destinations.size &&
        request.roleIds.distinct().size == request.roleIds.size &&
        request.choiceIds.distinct().size == request.choiceIds.size
