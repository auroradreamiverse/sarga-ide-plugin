package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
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
    val native = selected.mapNotNull { it.native }
    val revision = native.map { it.catalogueRevision }.distinct().singleOrNull()
    val roles = request.roleIds.ifEmpty { selected.flatMap { it.roles }.distinct() }
    val mode = request.mode ?: selectedModes(selected).singleOrNull()
    if (revision == null || mode == null || !admits(request, build, selected, roles, mode)) return null
    val currentChoices = selected.map { it.native?.cellChoices }
    if (currentChoices.all { it == null }) {
        return ReviewedTestMatrix(build, revision, roles, mode).takeIf { request.choiceIds.isEmpty() }
    }
    val chosen = selected.flatMap { test ->
        val options = test.native?.cellChoices ?: return null
        request.destinations.map { destination ->
            options.singleOrNull { choice ->
                choice.availability == "supported" && choice.prerequisites.isEmpty() &&
                    choice.destinationId == destination.id && choice.evidenceMode == mode &&
                    choice.roles.toSet() == roles.toSet() && choice.buildFormat == build.format &&
                    choice.buildReceiptId == build.receiptId && choice.buildDigest == build.identity
            } ?: return null
        }
    }.map { it.choiceId }
    if (request.choiceIds.isNotEmpty() && (request.choiceIds.distinct().size != request.choiceIds.size ||
            request.choiceIds.toSet() != chosen.toSet())) return null
    for (prior in request.cases) {
        val pin = prior.native ?: continue
        if (pin.cellChoices != null && build.receiptId in pin.eligibleBuildIds && pin.catalogueRevision != revision) return null
    }
    return ReviewedTestMatrix(build, revision, roles, mode, chosen)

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
        request.roleIds.distinct().size == request.roleIds.size
