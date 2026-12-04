package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoiceBuild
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
            if ("ide" !in channel.commands) return channel.unsupported("typed test discovery")
            val scope = SdkBuildScope.resolve(target)
            when {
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
        val requests = channel.ideAt(scope.root).discoveryRequests(scope.target)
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
                    items += page.items("items").map { decodeCase(scope, target, pin, it) }
                    cursor = if (page.hasNonNull("nextCursor")) sdkIdeText(page, "nextCursor") else null
                    require(cursor == null || seen.add(cursor)) { "Sarga repeated a test catalogue cursor." }
                }
            }
        } while (cursor != null)
        require(items.distinctBy { it.suite to it.id }.size == items.size) { "Sarga repeated a test case." }
        return Result.success(items)
    }

    fun decodeCase(
        scope: SdkBuildScope,
        target: TargetRef,
        revision: String,
        row: JsonNode,
    ): TestCaseRef {
        require(
            sdkIdeText(row, "targetId") == scope.target.sdkTargetId(),
        ) { "Sarga returned a test for another target." }
        val suite = sdkIdeText(row, "suiteId")
        val id = sdkIdeText(row, "caseId")
        val choices = row.path("cellChoices").map(::testChoice)
        require(
            choices.all { it.suiteId == suite && it.caseId == id } &&
                choices.distinctBy { it.choiceId }.size == choices.size,
        ) { "Sarga returned an unrelated or repeated test cell choice." }
        return TestCaseRef(
            id,
            suite,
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
                    choices,
                    row.path("destinationOptions").map { sdkDestination(it, setOf("testing.run")) },
                ),
        )
    }
}

private fun testChoice(row: JsonNode): NativeTestChoice {
    val build = row.required("build")
    return NativeTestChoice(
        sdkIdeText(row, "choiceId"),
        sdkIdeText(row, "suiteId"),
        sdkIdeText(row, "caseId"),
        sdkIdeText(row, "toolchainId"),
        sdkIdeText(row, "toolchainRevision"),
        row.strings("roleIds"),
        sdkIdeText(row, "destinationId"),
        sdkIdeText(row, "destinationKind"),
        sdkIdeText(row, "evidenceMode"),
        sdkIdeText(row, "platform"),
        sdkIdeText(row, "abi"),
        NativeTestChoiceBuild(
            sdkIdeText(build, "format"),
            build.path("receiptId").textValue(),
            build.path("digest").textValue(),
        ),
        sdkIdeText(row, "availability"),
        sdkIdeDiagnostics(row, "prerequisites"),
    )
}

private fun testSource(
    root: Path,
    source: JsonNode,
): URI? {
    val declared = source.path("file").textValue() ?: return null
    val resolved = root.resolve(declared).normalize()
    return resolved.takeIf { it.startsWith(root) && Files.isRegularFile(it) && it.toRealPath() == it }?.toUri()
}
