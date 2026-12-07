package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Reads native build actions and binds each offered action to its exact review identity. */
internal class SdkBuildCatalogue {
    fun list(
        query: (String, Map<String, Any>) -> Result<JsonNode>,
        target: TargetRef,
        projectRoot: Path,
        variant: String? = null,
        destinationId: String? = null,
        source: SdkBuildSourceSelection? = null,
    ): Result<List<BuildAction>> {
        var cursor: String? = null
        var revision: String? = null
        val cursors = mutableSetOf<String>()
        val actions = mutableListOf<BuildAction>()
        do {
            val payload =
                listOfNotNull(
                    variant?.let { "variantId" to it },
                    cursor?.let { "cursor" to it },
                    destinationId?.let { "destinationId" to it },
                ).toMap() + source?.payload.orEmpty()
            when (val reply = query("build.actions.list", payload)) {
                is Result.Failure -> {
                    return reply
                }

                is Result.Success -> {
                    val page = reply.value
                    source?.accept(page)
                    val pin = sdkIdeText(page, "revision")
                    require(
                        revision == null || revision == pin,
                    ) { "Sarga changed the build action catalogue while paging." }
                    revision = pin
                    actions += page.items("items").map { decode(target, projectRoot, it, destinationId) }
                    cursor = if (page.has("nextCursor")) sdkIdeText(page, "nextCursor") else null
                    require(cursor == null || cursors.add(cursor)) { "Sarga repeated a build action cursor." }
                }
            }
        } while (cursor != null)
        require(
            variant == null ||
                actions.all {
                    it.variant == variant
                },
        ) { "Sarga returned a build action for another variant." }
        require(
            actions.distinctBy(BuildAction::selectionFingerprint).size == actions.size,
        ) { "Sarga repeated a build action." }
        return Result.success(actions)
    }

    private fun decode(
        target: TargetRef,
        projectRoot: Path,
        action: JsonNode,
        destinationId: String?,
    ): BuildAction =
        BuildAction(
            id = sdkIdeText(action, "actionId"),
            variant = sdkIdeText(action, "variantId"),
            roles = action.strings("roleIds").also { require(it.isNotEmpty() && it.none(String::isBlank)) },
            platform = sdkIdeText(action, "platform"),
            architecture = sdkIdeText(action, "abi"),
            profile = sdkIdeText(action, "profileId"),
            toolchain = sdkIdeText(action, "toolchainId"),
            inputRevision = sdkIdeText(action, "inputRevision"),
            stages = action.strings("stages"),
            prerequisites = sdkIdeDiagnostics(action, "prerequisites"),
            selectionFingerprint = fingerprint(target, projectRoot, action, destinationId),
            native = action.get("native")?.let(::nativeAction),
        )

    private fun nativeAction(record: JsonNode): NativeBuildAction =
        NativeBuildAction(
            sdkIdeText(record, "engine"),
            sdkIdeText(record, "engineBaseline"),
            sdkIdeText(record, "role"),
            sdkIdeText(record, "toolchainRevision"),
            record.strings("entryIds"),
            record.strings("inputIds"),
        )

    private fun fingerprint(
        target: TargetRef,
        projectRoot: Path,
        action: JsonNode,
        destinationId: String?,
    ): String {
        val selection =
            listOf(
                target.workspace.id,
                target.workspace.root.toASCIIString(),
                target.workspace.revision,
                projectRoot.toUri().toASCIIString(),
                target.module,
                target.target,
                target.sdk,
                target.graphFingerprint,
                target.dialect.id,
                identityFields.map { sdkIdeText(action, it) },
                action.strings("roleIds"),
                action.strings("stages"),
                action.get("native"),
            ) + listOfNotNull(destinationId)
        val bytes = sdkIdeJson.writeValueAsBytes(selection)
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    private companion object {
        val identityFields =
            listOf("actionId", "variantId", "platform", "abi", "profileId", "toolchainId", "inputRevision")
    }
}
