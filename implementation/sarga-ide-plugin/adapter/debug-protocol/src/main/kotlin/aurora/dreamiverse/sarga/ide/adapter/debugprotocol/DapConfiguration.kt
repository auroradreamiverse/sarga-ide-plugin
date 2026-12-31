package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonDeserializer
import com.google.gson.JsonParseException
import java.nio.file.Files
import java.nio.file.Path

/** Pins the adapter process and its incoming native-editor configuration to one reviewed target. */
internal class DapConfiguration(
    val target: TargetRef,
    private val gson: Gson = protocolJson,
) {
    fun launch(arguments: Map<String, Any>): DapLaunchSelection {
        val selected = decode(arguments, DapLaunchSelection::class.java)
        require(selected.request.build.target == target && selected.request.launch.target == target) {
            "The launch must use the selected project target and revision."
        }
        require(selected.role.isNotBlank()) { "Choose the runtime role to debug." }
        return selected
    }

    fun adoption(arguments: Map<String, Any>): DebugSessionAdoption? {
        val fields = arguments["sarga"] as? Map<*, *>
        if (fields?.containsKey("snapshot") != true) return null
        val selected = decode(arguments, DebugSessionAdoption::class.java)
        require(selected.snapshot.run.build.target == target) {
            "Use the reviewed configuration stop for the selected target."
        }
        return selected
    }

    fun attach(arguments: Map<String, Any>): DebugRequest {
        val request = decode(arguments, DebugRequest::class.java)
        require(request.run.build.target == target && request.expectedBuild == request.run.build.identity) {
            "Attach to the selected target and exact running build."
        }
        return request
    }

    fun reviewedSource(arguments: Map<String, Any>): SourceSpan? {
        val provided = arguments["sargaSource"] ?: return null
        val source = decode(mapOf("sarga" to provided), SourceSpan::class.java)
        val uri = requireNotNull(source.uri) { "Select a local source file for the Debug review." }
        require(
            uri.scheme == "file" && uri.authority == null &&
                source.contentDigest?.matches(Regex("[a-f0-9]{64}")) == true,
        ) {
            "Use the verified saved source revision from the Debug review."
        }
        return source
    }

    private fun <T> decode(
        arguments: Map<String, Any>,
        type: Class<T>,
    ): T {
        val selection =
            arguments["sarga"] ?: throw IllegalArgumentException("The debug configuration requires a Sarga selection.")
        return try {
            requireNotNull(gson.fromJson(gson.toJsonTree(selection), type)) {
                "The debug configuration requires a Sarga selection."
            }
        } catch (failure: JsonParseException) {
            throw IllegalArgumentException(failure.message, failure)
        }
    }

    companion object {
        fun fromArgs(args: Array<String>): DapConfiguration {
            require(args.size == 2 && args[0] == "--target") { "Use --target with the selected Sarga target JSON." }
            val target = checkNotNull(protocolJson.fromJson(args[1], TargetRef::class.java))
            requireNotNull(target.dialect) { "Select the project authoring dialect." }
            require(
                target.graphFingerprint.isNotBlank() && target.sdk.isNotBlank() && target.target.isNotBlank() &&
                    target.module.startsWith(':') && target.workspace.revision >= 0 &&
                    target.workspace.id.isNotBlank() && Files.isDirectory(Path.of(target.workspace.root)),
            ) {
                "Choose the imported Sarga project, target and SDK revision."
            }
            return DapConfiguration(target)
        }
    }
}

internal data class DapLaunchSelection(
    val request: BuildRunRequest,
    val role: String,
)

private val protocolJson =
    GsonBuilder()
        .registerTypeAdapter(
            SourceDialect::class.java,
            JsonDeserializer<SourceDialect> { json, _, _ ->
                val value = json.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
                val dialect =
                    when {
                        value == null -> {
                            null
                        }

                        value.isNumber -> {
                            runCatching { value.asBigDecimal.intValueExact() }.getOrNull()?.let(
                                SourceDialect.entries::getOrNull,
                            )
                        }

                        else -> {
                            SourceDialect.entries.firstOrNull { it.id == value.asString || it.name == value.asString }
                        }
                    }
                dialect ?: throw JsonParseException("Unknown Sarga project dialect.")
            },
        ).create()
