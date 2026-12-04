package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.util.concurrent.ConcurrentHashMap

/** Connects DAP and language-server requests to the debug operations advertised by the installed SDK. */
internal class SdkNativeDebugger(
    private val channel: SdkConnection,
) : SdkDebugAccess {
    private val sessions = ConcurrentHashMap<RunRef, SdkDebugSession>()

    override fun attach(request: DebugRequest): Operation<DebugSnapshot> =
        SdkOperation("debug.attach") {
            val run = request.run
            val target = run.build.target
            when {
                target == null || request.expectedBuild != run.build.identity ||
                    !request.grant.approvesSdkAction(target, "debug.attach") -> {
                    sdkFailure("sdk.unapproved", "Approve the exact run, build and debugger context.")
                }

                run.sdkReview == null || "ide" !in channel.commands -> {
                    channel.unsupported("runtime debugging")
                }

                else -> {
                    attachNative(SdkRunBinding(channel, run, request.world))
                }
            }
        }

    private fun SdkOperation<DebugSnapshot>.attachNative(run: SdkRunBinding): Result<DebugSnapshot> {
        if (isCancelled) return sdkCancelled()
        val binding = run.binding()
        val started =
            when (val approval = run.reviewAttachment(binding)) {
                is Result.Failure -> {
                    approval
                }

                is Result.Success -> {
                    if (isCancelled) sdkCancelled() else run.requests.start("debug.attach", approval.value)
                }
            }
        return when (started) {
            is Result.Failure -> {
                started
            }

            is Result.Success -> {
                val operation = started.value
                cancelThrough(operation::cancel)
                val completed = operation.observe {}
                if (sdkIdeText(completed, "status") != "ok") {
                    Result.failure(sdkIdeDiagnostics(completed))
                } else {
                    acceptAttachment(run, binding, completed.required("result"), isCancelled)
                }
            }
        }
    }

    private fun acceptAttachment(
        run: SdkRunBinding,
        binding: Map<String, String>,
        result: JsonNode,
        cancelled: Boolean,
    ): Result<DebugSnapshot> {
        require(
            sdkIdeText(result, "ownerGeneration") == run.review.hostGeneration &&
                result.required("binding") == sdkIdeJson.valueToTree<JsonNode>(binding),
        ) {
            "Sarga attached to a different run, process or SDK owner."
        }
        val session = SdkDebugSession(run, result)
        return when {
            cancelled -> {
                session.detach()
                sdkCancelled()
            }

            sessions.putIfAbsent(run.run, session) != null -> {
                session.detach()
                sdkFailure("sdk.debug-active", "A debugger is already attached to this run.")
            }

            else -> {
                Result.success(session.initial)
            }
        }
    }

    override fun observe(session: DebugSessionRef): Operation<DebugSnapshot> =
        SdkOperation("debug.observe") {
            val attached = sessions[session.run]?.takeIf { it.initial.sessionId == session.sessionId }
            if (attached == null) {
                missing(session.run, "runtime debugger events")
            } else {
                attached.observe(this) { sessions.remove(session.run, attached) }
            }
        }

    @Suppress("TooGenericExceptionCaught")
    override fun command(command: DebugCommand): Result<DebugSnapshot> {
        val session =
            sessions[command.run]?.takeIf { it.initial.sessionId == command.sessionId }
                ?: return missing(command.run, "runtime debugger commands")
        return try {
            session.command(command).also {
                if (it is Result.Success && command.action == "detach") sessions.remove(command.run, session)
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.debug-control", failure)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun detach(run: RunRef): Result<Unit> {
        val active = sessions[run] ?: return missing(run, "runtime debugger detach")
        return try {
            active.detach().also { if (it is Result.Success) sessions.remove(run, active) }
        } catch (failure: Exception) {
            sdkFailure("sdk.debug-detach", failure)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun checkManagedAttach(
        target: TargetRef,
        destinationId: String,
    ): Result<Unit> =
        try {
            when {
                target.workspace != channel.workspace -> {
                    sdkFailure("sdk.workspace", "Select the active IDE workspace revision.")
                }

                destinationId == "local" || "ide" !in channel.commands -> {
                    channel.unsupported("attaching to a reviewed run on the selected destination")
                }

                else -> {
                    managedAttachCapability(target)
                }
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.debug-capabilities", failure)
        }

    private fun managedAttachCapability(target: TargetRef): Result<Unit> {
        val scope = SdkBuildScope.resolve(target)
        val requests = channel.ideAt(scope.root).buildCatalogueRequests(scope.target)
        return when (val result = requests.capabilities(setOf("debug.attach"))) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                if ("debug.attach" in result.value.available) {
                    Result.success(Unit)
                } else {
                    result.value.unavailable["debug.attach"]?.let { Result.failure(listOf(it)) }
                        ?: channel.unsupported("attaching to a reviewed run on the selected destination")
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun checkInteractiveLaunch(target: TargetRef): Result<Nothing> =
        try {
            val scope = SdkBuildScope.resolve(target)
            val requests = channel.ideAt(scope.root).buildCatalogueRequests(scope.target)
            when (val result = requests.query("capabilities.list", mapOf("operationIds" to listOf("debug.launch")))) {
                is Result.Failure -> {
                    result
                }

                is Result.Success -> {
                    val entry = result.value.items("items").single { sdkIdeText(it, "operationId") == "debug.launch" }
                    val diagnostics = sdkIdeDiagnostics(entry, "prerequisites")
                    if (diagnostics.isEmpty()) {
                        sdkFailure(
                            "sdk.unsupported",
                            "Direct debugger launch requires an SDK-managed run with independent stop and detach. " +
                                "Attach to an existing reviewed run to debug this role.",
                        )
                    } else {
                        Result.failure(diagnostics)
                    }
                }
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.debug-capabilities", failure)
        }

    fun clear() = sessions.clear()

    private fun missing(
        run: RunRef,
        feature: String,
    ): Result<Nothing> =
        if (run.sdkReview == null) {
            channel.unsupported(feature)
        } else {
            sdkFailure("sdk.debug-stale", "Attach to the exact active SDK debugger session.")
        }
}
