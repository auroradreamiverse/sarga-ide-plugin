package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildDetails
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Reads native build actions and binds each offered action to its exact review identity. */
internal class SdkBuildCatalogue {
    fun list(
        requests: SdkIdeRequests,
        target: TargetRef,
        projectRoot: Path,
        variant: String? = null,
    ): Result<List<BuildAction>> {
        var cursor: String? = null
        val cursors = mutableSetOf<String>()
        val actions = mutableListOf<BuildAction>()
        do {
            val payload = listOfNotNull(variant?.let { "variantId" to it }, cursor?.let { "cursor" to it }).toMap()
            when (val reply = requests.query("build.actions.list", payload)) {
                is Result.Failure -> {
                    return reply
                }

                is Result.Success -> {
                    actions += reply.value.items("items").map { decode(target, projectRoot, it) }
                    cursor = reply.value.path("nextCursor").textValue()
                    require(cursor == null || cursors.add(cursor)) { "Sarga repeated a build action cursor." }
                }
            }
        } while (cursor != null)
        return Result.success(actions)
    }

    private fun decode(
        target: TargetRef,
        projectRoot: Path,
        action: JsonNode,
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
            selectionFingerprint = fingerprint(target, projectRoot, action),
            native = action.get("native")?.let(::nativeDetails),
        )

    private fun nativeDetails(value: JsonNode): NativeBuildDetails {
        require(value.isObject)
        val inputs = value.strings("inputIds")
        require(inputs.none(String::isBlank) && inputs.distinct() == inputs)
        return NativeBuildDetails(
            sdkIdeText(value, "engine"), sdkIdeText(value, "engineBaseline"), sdkIdeText(value, "role"),
            sdkIdeText(value, "toolchainRevision"), value.strings("entryIds"), inputs,
        )
    }

    private fun fingerprint(
        target: TargetRef,
        projectRoot: Path,
        action: JsonNode,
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
            ) + listOfNotNull(action.get("native")?.let(::nativeDetails))
        val bytes = sdkIdeJson.writeValueAsBytes(selection)
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    private companion object {
        val identityFields =
            listOf("actionId", "variantId", "platform", "abi", "profileId", "toolchainId", "inputRevision")
    }
}
