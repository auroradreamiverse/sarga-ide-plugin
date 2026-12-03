package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import org.eclipse.lsp4j.jsonrpc.json.adapters.EnumTypeAdapter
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

    fun attach(arguments: Map<String, Any>): DebugRequest {
        val request = decode(arguments, DebugRequest::class.java)
        require(request.run.build.target == target && request.expectedBuild == request.run.build.identity) {
            "Attach to the selected target and exact running build."
        }
        return request
    }

    private fun <T> decode(
        arguments: Map<String, Any>,
        type: Class<T>,
    ): T {
        val selection =
            arguments["sarga"] ?: throw IllegalArgumentException("The debug configuration requires a Sarga selection.")
        return checkNotNull(gson.fromJson(gson.toJsonTree(selection), type))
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

private val protocolJson = GsonBuilder().registerTypeAdapterFactory(EnumTypeAdapter.Factory()).create()
