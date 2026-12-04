package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Reads the SDK catalogue under the selected target and optional saved build. */
internal class SdkTestCatalogue(
    private val channel: SdkConnection,
) {
    private val saved = SdkSavedReceipts(channel)

    @Suppress("TooGenericExceptionCaught")
    fun discover(
        target: TargetRef,
        build: ArtefactRef? = null,
    ): Result<List<TestCaseRef>> =
        try {
            val scope = saved.scope(target)
            when {
                scope == null -> {
                    channel.unsupported("typed test discovery")
                }

                build == null -> {
                    read(scope, target, null)
                }

                build.receiptId == null || build.target != target -> {
                    sdkFailure("testing.build", "Choose a retained test build for this target.")
                }

                else -> {
                    when (val verified = saved.open(scope, build)) {
                        is Result.Failure -> verified
                        is Result.Success -> read(scope, target, verified.value.ref)
                    }
                }
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.tests-discover", failure, "The selected Sarga SDK could not read the test catalogue.")
        }

    private fun read(
        scope: SdkBuildScope,
        target: TargetRef,
        build: ArtefactRef?,
    ): Result<List<TestCaseRef>> {
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        val items = mutableListOf<TestCaseRef>()
        val seen = hashSetOf<String>()
        var cursor: String? = null
        var revision: String? = null
        do {
            val selection =
                buildMap {
                    build?.receiptId?.let { put("buildReceiptId", it) }
                    cursor?.let { put("cursor", it) }
                }
            when (val response = requests.query("tests.discover", selection)) {
                is Result.Failure -> {
                    return response
                }

                is Result.Success -> {
                    val page = response.value
                    val pin = sdkIdeText(page, "revision")
                    require(revision == null || revision == pin) { "Sarga changed the test catalogue while paging." }
                    revision = pin
                    items += page.items("items").map { test(scope, target, pin, it) }
                    cursor = page.path("nextCursor").textValue()
                    require(cursor == null || seen.add(cursor)) { "Sarga repeated a test catalogue cursor." }
                }
            }
        } while (cursor != null)
        require(items.distinctBy { it.suite to it.id }.size == items.size) { "Sarga repeated a test case." }
        return Result.success(items)
    }

    private fun test(
        scope: SdkBuildScope,
        target: TargetRef,
        revision: String,
        row: JsonNode,
    ): TestCaseRef {
        require(
            sdkIdeText(row, "targetId") == scope.target.sdkTargetId(),
        ) { "Sarga returned a test for another target." }
        return TestCaseRef(
            sdkIdeText(row, "caseId"),
            sdkIdeText(row, "suiteId"),
            target,
            row.strings("roleIds"),
            null,
            native =
                NativeTestCase(
                    revision,
                    row.strings("modes"),
                    row.strings("destinationIds"),
                    row.strings("eligibleBuildIds"),
                    testSource(scope.root, row.path("source")),
                    row.get("destinationOptions")?.map { destination ->
                        val id = sdkIdeText(destination, "destinationId")
                        val revision = sdkIdeText(destination, "sdkVersion")
                        require(id in row.strings("destinationIds"))
                        RunDestination(id, sdkIdeText(destination, "platform"), sdkIdeText(destination, "kind"), revision,
                            sdkIdeText(destination, "abi"), CapabilitySet(emptySet(), emptyMap(), revision),
                            prerequisites = sdkIdeDiagnostics(destination, "prerequisites"))
                    }.orEmpty(),
                    row.get("cellChoices")?.map { testChoice(row, it) }?.also { choices ->
                        require(choices.distinctBy { it.choiceId }.size == choices.size)
                    },
                ),
        )
    }

    private fun testChoice(case: JsonNode, row: JsonNode): NativeTestChoice {
        for (field in listOf("suiteId", "caseId")) require(sdkIdeText(case, field) == sdkIdeText(row, field))
        val roles = row.strings("roleIds")
        val destination = sdkIdeText(row, "destinationId")
        val mode = sdkIdeText(row, "evidenceMode")
        val build = row.required("build")
        val id = build.path("receiptId").textValue()
        val digest = build.path("digest").textValue()
        val availability = sdkIdeText(row, "availability")
        require(availability in setOf("supported", "unsupported", "missingPrerequisites"))
        require(roles.isNotEmpty() && case.strings("roleIds").containsAll(roles) &&
            destination in case.strings("destinationIds") && mode in case.strings("modes"))
        require((id == null) == (digest == null) && (id == null || id in case.strings("eligibleBuildIds") &&
            checkNotNull(digest).matches(Regex("[0-9a-f]{64}"))))
        return NativeTestChoice(sdkIdeText(row, "choiceId"), sdkIdeText(row, "toolchainId"),
            sdkIdeText(row, "toolchainRevision"), roles, destination, sdkIdeText(row, "destinationKind"), mode,
            sdkIdeText(row, "platform"), sdkIdeText(row, "abi"), sdkIdeText(build, "format"), id, digest,
            availability, sdkIdeDiagnostics(row, "prerequisites"))
    }
}

private fun testSource(
    root: Path,
    source: JsonNode,
): URI? {
    val declared = source.path("file").textValue() ?: return null
    val resolved = root.resolve(declared).normalize()
    return resolved.takeIf { it.startsWith(root) && Files.isRegularFile(it) && it.toRealPath() == it }?.toUri()
}
