package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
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

    override fun adopt(request: DebugSessionAdoption): Operation<DebugSnapshot> =
        SdkOperation("debug.adopt") {
            val snapshot = request.snapshot
            val run = snapshot.run
            val target = run.build.target
            val approved = target?.let { request.grant.approvesSdkAction(it, "debug.launch") } == true
            val stopped = snapshot.mode == "paused" && snapshot.stoppedThreadId != null
            if (!approved || !stopped || run.sdkReview == null) {
                return@SdkOperation sdkFailure("sdk.unapproved", "Choose the reviewed native configuration stop.")
            }
            val binding = SdkRunBinding(channel, run, snapshot.world)
            adoptVerifiedStop(binding, snapshot, sessions)
        }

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
                ideFailure(completed, "sdk.debug-attach", "Sarga ended attachment without a debugger or diagnostic.")
                    ?: acceptAttachment(run, binding, completed.required("result"), run.debuggerMode, isCancelled)
            }
        }
    }

    private fun acceptAttachment(
        run: SdkRunBinding,
        binding: Map<String, String>,
        result: JsonNode,
        expectedMode: String,
        cancelled: Boolean,
    ): Result<DebugSnapshot> {
        require(
            sdkIdeText(result, "ownerGeneration") == run.review.hostGeneration &&
                result.required("binding") == sdkIdeJson.valueToTree<JsonNode>(binding),
        ) {
            "Sarga attached to a different run, process or SDK owner."
        }
        require(sdkIdeText(result, "mode") == expectedMode) {
            "Sarga attached in a different debugger mode than the approved review."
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
                missing(channel, session.run, "runtime debugger events")
            } else {
                attached.observe(this) { sessions.remove(session.run, attached) }
            }
        }

    @Suppress("TooGenericExceptionCaught")
    override fun command(command: DebugCommand): Result<DebugSnapshot> {
        val session =
            sessions[command.run]?.takeIf { it.initial.sessionId == command.sessionId }
                ?: return missing(channel, command.run, "runtime debugger commands")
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
        val active = sessions[run] ?: return missing(channel, run, "runtime debugger detach")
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
                    managedAttachCapability(channel, target)
                }
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.debug-capabilities", failure)
        }

    override fun launch(request: DebugLaunchRequest): Operation<DebugSnapshot> =
        SdkOperation("debug.launch") {
            SdkDebugLaunch(channel).start(request, this) { run, binding, admission ->
                acceptAttachment(run, binding, admission, "interactive", isCancelled)
            }
        }

    fun adoptedStopRequests(run: RunRef): SdkIdeRequests? = sessions[run]?.adoptedStopRequests()

    fun clear() = sessions.clear()
}

private fun managedAttachCapability(
    channel: SdkConnection,
    target: TargetRef,
): Result<Unit> {
    val scope = SdkBuildScope.resolve(target)
    val requests = channel.ideAt(scope.root).discoveryRequests(scope.target)
    return when (val result = requests.capabilities(setOf("debug.attach"))) {
        is Result.Failure -> {
            result
        }

        is Result.Success -> {
            val capabilities = result.value.capabilities
            if ("debug.attach" in capabilities.available) {
                Result.success(Unit)
            } else {
                capabilities.unavailable["debug.attach"]?.let { Result.failure(listOf(it)) }
                    ?: channel.unsupported("attaching to a reviewed run on the selected destination")
            }
        }
    }
}

private fun adoptVerifiedStop(
    binding: SdkRunBinding,
    snapshot: DebugSnapshot,
    sessions: MutableMap<RunRef, SdkDebugSession>,
): Result<DebugSnapshot> {
    val session = SdkDebugSession(binding, snapshot, adoptedConfigurationStop = true)
    val command =
        DebugCommand(
            binding.run,
            "stack",
            null,
            null,
            null,
            snapshot.revision,
            snapshot.sessionId,
            threadId = snapshot.stoppedThreadId,
        )
    return when (val native = session.command(command)) {
        is Result.Failure -> {
            native
        }

        is Result.Success -> {
            require(native.value.frames.all { it.threadId == snapshot.stoppedThreadId }) {
                "Sarga did not report the reviewed configuration-stop thread."
            }
            if (sessions.putIfAbsent(binding.run, session) == null) {
                native
            } else {
                sdkFailure("sdk.debug-active", "A debugger is already attached to this run.")
            }
        }
    }
}

private fun missing(
    channel: SdkConnection,
    run: RunRef,
    feature: String,
): Result<Nothing> =
    if (run.sdkReview == null) {
        channel.unsupported(feature)
    } else {
        sdkFailure("sdk.debug-stale", "Attach to the exact active SDK debugger session.")
    }
